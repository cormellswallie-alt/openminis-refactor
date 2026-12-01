package com.openminis.app.capture

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import com.openminis.app.sandbox.root.RootSandboxManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Singleton orchestrator for Real Packet Capture (L3/L4 PCAP + L7 Transparent
 * HTTPS MITM).
 *
 * Stores session artifacts under:
 * `<filesDir>/minis-global/shared/captures/<session-id>/`
 * which is also exposed inside the Linux sandbox as:
 * `/var/minis/shared/captures/<session-id>/`
 */
object PacketCaptureManager {

    private const val MAX_PACKETS = 1000
    private const val MAX_FLOWS = 500
    private const val SHARED_RELATIVE_PREFIX = "minis-global/shared"
    private const val GUEST_SHARED_PREFIX = "/var/minis/shared"

    private val lifecycleLock = Any()
    private val bufferLock = Any()
    private val flowFileLock = Any()

    private val _state = MutableStateFlow(PacketCaptureState())
    val state: StateFlow<PacketCaptureState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var pcapRunner: PcapCaptureRunner? = null

    @Volatile
    private var mitmServer: MitmProxyServer? = null

    private var flowWriter: BufferedWriter? = null

    private val packetRing = ArrayDeque<CapturedPacket>(MAX_PACKETS)
    private val flowRing = ArrayDeque<CapturedHttpFlow>(MAX_FLOWS)
    private val totalPacketCount = AtomicLong(0L)
    private val totalFlowCount = AtomicLong(0L)

    private val startupSelfHealScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    fun init(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        refreshStatus()
        scheduleStartupSelfHeal()
    }

    /**
     * One-time background self-healing after app launch:
     * 1. Cleans up any orphaned `OPENMINIS_MITM` iptables rules left behind if the app was force-stopped.
     * 2. Restores Android's stock system CA store if a prior tmpfs overlay left system CAs unreadable
     *    to untrusted_app (`CertPathValidatorException: Trust anchor for certification path not found`).
     */
    private fun scheduleStartupSelfHeal() {
        if (!startupSelfHealScheduled.compareAndSet(false, true)) return
        Thread({
            runCatching {
                // Give RootSandboxManager.init() a brief window to finish initial probe.
                val deadline = System.currentTimeMillis() + 5_000L
                while (RootSandboxManager.snapshot.value.status == com.openminis.app.sandbox.root.SandboxRuntimeStatus.CHECKING &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(150L)
                }
                if (!RootSandboxManager.isRootActive) return@runCatching
                if (mitmServer?.isRunning != true) {
                    IptablesRedirector.cleanup()
                }
                if (MitmCaManager.healBrokenSystemCaOverlayIfNeeded()) {
                    refreshStatus()
                }
            }
        }, "openminis-capture-selfheal").apply { isDaemon = true }.start()
    }

    fun refreshStatus(): PacketCaptureState {
        val ctx = appContext
        val caStatus = if (ctx != null) MitmCaManager.getCaStatus(ctx) else CaInstallStatus()
        val ifaces = listInterfaces()
        val updated = _state.value.copy(
            pcapRunning = pcapRunner?.isRunning == true,
            mitmRunning = mitmServer?.isRunning == true,
            caStatus = caStatus,
            interfaces = ifaces,
        )
        _state.value = updated
        return updated
    }

    fun listInterfaces(): List<NetworkInterfaceInfo> {
        val result = mutableListOf<NetworkInterfaceInfo>()
        runCatching {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en != null && en.hasMoreElements()) {
                val nif = en.nextElement()
                val addrs = mutableListOf<String>()
                val inetEn = nif.inetAddresses
                while (inetEn.hasMoreElements()) {
                    val addr = inetEn.nextElement()
                    val formatted = when (addr) {
                        is Inet4Address -> addr.hostAddress
                        is Inet6Address -> addr.hostAddress?.substringBefore('%')
                        else -> addr.hostAddress
                    }
                    if (!formatted.isNullOrBlank()) {
                        addrs += formatted
                    }
                }
                result += NetworkInterfaceInfo(
                    name = nif.name,
                    addresses = addrs,
                    isUp = runCatching { nif.isUp }.getOrDefault(false),
                )
            }
        }

        // Enrich with root `ip -o addr` if standard Java API was restricted.
        if (result.isEmpty() && RootSandboxManager.isRootActive) {
            val exec = RootSandboxManager.execRoot(
                shellScript = "ip -o addr show 2>/dev/null || true",
                timeoutMs = 5_000L,
                globalMountNamespace = true,
            )
            val grouped = LinkedHashMap<String, MutableList<String>>()
            exec.stdout.lineSequence().forEach { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 4) {
                    val name = parts[1].trimEnd(':')
                    val addr = parts[3].substringBefore('/')
                    grouped.getOrPut(name) { mutableListOf() }.add(addr)
                }
            }
            grouped.forEach { (name, addrs) ->
                result += NetworkInterfaceInfo(name = name, addresses = addrs, isUp = true)
            }
        }

        val sorted = result.sortedWith(
            compareByDescending<NetworkInterfaceInfo> { it.isUp }
                .thenBy { it.name == "lo" }
                .thenBy { it.name },
        )
        _state.value = _state.value.copy(interfaces = sorted)
        return sorted
    }

    fun installSystemCa(): CaInstallStatus {
        val ctx = requireContext()
        val status = MitmCaManager.installSystemCa(ctx)
        _state.value = _state.value.copy(
            caStatus = status,
            lastError = if (status.installedInSystem) null else status.detail,
        )
        return status
    }

    fun uninstallSystemCa(): CaInstallStatus {
        val ctx = requireContext()
        val status = MitmCaManager.uninstallSystemCa(ctx)
        _state.value = _state.value.copy(caStatus = status)
        return status
    }

    @Volatile
    private var lastPcapBackend: String = "libminis_pcap.so"

    @Volatile
    private var lastPcapNote: String = ""

    @Volatile
    private var lastPcapRawCount: Long = 0L

    fun getLastPcapDiagnostics(): Triple<String, String, Long> =
        Triple(lastPcapBackend, lastPcapNote, pcapRunner?.rawObservedCount ?: lastPcapRawCount)

    fun awaitPcapFinish(timeoutMs: Long): Boolean =
        pcapRunner?.awaitFinish(timeoutMs) ?: true

    fun startPcap(
        config: PcapCaptureConfig = PcapCaptureConfig(),
        replaceIfRunning: Boolean = true,
    ): Result<PacketCaptureState> {
        synchronized(lifecycleLock) {
            val ctx = appContext
                ?: return Result.failure(IllegalStateException("PacketCaptureManager.init(context) not called"))
            if (pcapRunner?.isRunning == true) {
                if (replaceIfRunning) {
                    pcapRunner?.stop()
                    pcapRunner = null
                } else {
                    return Result.failure(IllegalStateException("PCAP capture is already running"))
                }
            }
            if (!RootSandboxManager.isRootActive) {
                val err = "Root access is required for L3/L4 PCAP capture"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(IllegalStateException(err))
            }

            val effectiveUid = resolveEffectiveUid(ctx, config.packageName, config.targetUid)
            if (config.packageName.isNotBlank() && effectiveUid < 0) {
                val err = "Package not found: ${config.packageName}"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(IllegalArgumentException(err))
            }
            val effectiveConfig = config.copy(targetUid = effectiveUid)

            // Clear stale packet ring when starting a fresh PCAP run so inspect returns current session packets.
            synchronized(bufferLock) {
                packetRing.clear()
                totalPacketCount.set(0L)
            }
            lastPcapRawCount = 0L

            val (sessionId, sessionDir) = ensureActiveSessionDir(ctx)
            val pcapFile = File(sessionDir, "capture.pcap")

            lateinit var runnerRef: PcapCaptureRunner
            val runner = PcapCaptureRunner(
                context = ctx,
                onPacket = { pkt -> recordPacket(pkt) },
                onStopped = { error ->
                    synchronized(lifecycleLock) {
                        lastPcapRawCount = runnerRef.rawObservedCount
                        if (pcapRunner === runnerRef) {
                            pcapRunner = null
                        }
                        _state.value = _state.value.copy(
                            pcapRunning = false,
                            activePcapConfig = null,
                            lastError = error ?: _state.value.lastError,
                        )
                    }
                },
            )
            runnerRef = runner

            val startRes = runner.start(effectiveConfig, pcapFile)
            if (startRes.isFailure) {
                val err = startRes.exceptionOrNull()?.message ?: "Failed to start PCAP capture"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(startRes.exceptionOrNull() ?: IllegalStateException(err))
            }

            pcapRunner = runner
            lastPcapBackend = runner.activeBackend
            lastPcapNote = runner.startupNote
            val nextState = _state.value.copy(
                pcapRunning = true,
                sessionId = sessionId,
                sessionDir = sessionDir.absolutePath,
                pcapPath = pcapFile.absolutePath,
                packetCount = 0L,
                packets = emptyList(),
                activePcapConfig = effectiveConfig,
                lastError = null,
            )
            _state.value = nextState
            return Result.success(nextState)
        }
    }

    fun startMitm(
        config: MitmCaptureConfig = MitmCaptureConfig(),
        replaceIfRunning: Boolean = true,
    ): Result<PacketCaptureState> {
        synchronized(lifecycleLock) {
            val ctx = appContext
                ?: return Result.failure(IllegalStateException("PacketCaptureManager.init(context) not called"))
            if (mitmServer?.isRunning == true) {
                if (replaceIfRunning) {
                    IptablesRedirector.cleanup()
                    mitmServer?.stop()
                    mitmServer = null
                    closeFlowWriter()
                } else {
                    return Result.failure(IllegalStateException("MITM proxy is already running"))
                }
            }
            if (!RootSandboxManager.isRootActive) {
                val err = "Root access is required for transparent iptables MITM capture"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(IllegalStateException(err))
            }

            val effectiveUid = resolveEffectiveUid(ctx, config.packageName, config.targetUid)
            if (config.packageName.isNotBlank() && effectiveUid < 0) {
                val err = "Package not found: ${config.packageName}"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(IllegalArgumentException(err))
            }

            // Clear stale flow ring so inspect returns fresh HTTP/HTTPS flows for this session.
            synchronized(bufferLock) {
                flowRing.clear()
                totalFlowCount.set(0L)
            }

            val validPorts = config.ports.filter { it in 1..65535 }.distinct().ifEmpty { listOf(80, 443) }
            val (sessionId, sessionDir) = ensureActiveSessionDir(ctx)
            val flowsFile = File(sessionDir, "flows.jsonl")

            runCatching { MitmCaManager.ensureCaInitialized(ctx) }.onFailure { e ->
                val err = "Failed to initialize MITM Root CA: ${e.message}"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(e)
            }

            openFlowWriter(flowsFile)

            val server = MitmProxyServer(
                context = ctx,
                caManager = MitmCaManager,
                onFlow = { flow -> recordFlow(flow) },
            )

            val boundPort = try {
                server.start(config.proxyPort)
            } catch (e: Throwable) {
                closeFlowWriter()
                val err = "Failed to start local MITM server: ${e.message}"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(e)
            }

            val myUid = Process.myUid()
            val redirectRes = IptablesRedirector.apply(
                proxyPort = boundPort,
                myUid = myUid,
                ports = validPorts,
                targetUid = effectiveUid,
            )
            if (redirectRes.isFailure) {
                server.stop()
                closeFlowWriter()
                val err = redirectRes.exceptionOrNull()?.message ?: "iptables redirect failed"
                _state.value = _state.value.copy(lastError = err)
                return Result.failure(redirectRes.exceptionOrNull() ?: IllegalStateException(err))
            }

            mitmServer = server
            val effectiveConfig = config.copy(
                ports = validPorts,
                targetUid = effectiveUid,
                proxyPort = boundPort,
            )
            val caStatus = MitmCaManager.getCaStatus(ctx)
            val nextState = _state.value.copy(
                mitmRunning = true,
                sessionId = sessionId,
                sessionDir = sessionDir.absolutePath,
                flowsPath = flowsFile.absolutePath,
                flowCount = 0L,
                flows = emptyList(),
                caStatus = caStatus,
                activeMitmConfig = effectiveConfig,
                lastError = null,
            )
            _state.value = nextState
            return Result.success(nextState)
        }
    }

    fun stopPcap(): PacketCaptureState {
        synchronized(lifecycleLock) {
            pcapRunner?.stop()
            pcapRunner = null
            val next = _state.value.copy(
                pcapRunning = false,
                activePcapConfig = null,
            )
            _state.value = next
            return next
        }
    }

    fun stopMitm(): PacketCaptureState {
        synchronized(lifecycleLock) {
            // Always clean up iptables rules first so device traffic is never left redirected.
            IptablesRedirector.cleanup()
            mitmServer?.stop()
            mitmServer = null
            closeFlowWriter()
            val next = _state.value.copy(
                mitmRunning = false,
                activeMitmConfig = null,
            )
            _state.value = next
            return next
        }
    }

    fun stopAll(): PacketCaptureState {
        stopMitm()
        return stopPcap()
    }

    fun clearCaptured() {
        synchronized(bufferLock) {
            packetRing.clear()
            flowRing.clear()
            totalPacketCount.set(0L)
            totalFlowCount.set(0L)
        }
        _state.value = _state.value.copy(
            packetCount = 0L,
            flowCount = 0L,
            packets = emptyList(),
            flows = emptyList(),
            lastError = null,
        )
    }

    fun queryFlows(
        host: String? = null,
        method: String? = null,
        status: Int? = null,
        packageName: String? = null,
        query: String? = null,
        limit: Int = 50,
    ): List<CapturedHttpFlow> {
        val snapshot = synchronized(bufferLock) { flowRing.toList() }
        val hostNeedle = host?.trim().orEmpty()
        val methodNeedle = method?.trim().orEmpty()
        val pkgNeedle = packageName?.trim().orEmpty()
        val qNeedle = query?.trim().orEmpty()
        val maxItems = limit.coerceIn(1, MAX_FLOWS)

        return snapshot.asReversed().asSequence()
            .filter { f ->
                (hostNeedle.isEmpty() || f.host.contains(hostNeedle, ignoreCase = true) || f.url.contains(hostNeedle, ignoreCase = true)) &&
                    (methodNeedle.isEmpty() || f.method.equals(methodNeedle, ignoreCase = true)) &&
                    (status == null || status <= 0 || f.statusCode == status) &&
                    (pkgNeedle.isEmpty() || f.packageName.contains(pkgNeedle, ignoreCase = true)) &&
                    (qNeedle.isEmpty() ||
                        f.url.contains(qNeedle, ignoreCase = true) ||
                        f.requestBodyPreview.contains(qNeedle, ignoreCase = true) ||
                        f.responseBodyPreview.contains(qNeedle, ignoreCase = true) ||
                        f.requestHeaders.entries.any { it.key.contains(qNeedle, true) || it.value.contains(qNeedle, true) } ||
                        f.responseHeaders.entries.any { it.key.contains(qNeedle, true) || it.value.contains(qNeedle, true) })
            }
            .take(maxItems)
            .toList()
    }

    fun queryPackets(
        protocol: String? = null,
        host: String? = null,
        port: Int? = null,
        packageName: String? = null,
        limit: Int = 100,
    ): List<CapturedPacket> {
        val snapshot = synchronized(bufferLock) { packetRing.toList() }
        val protoNeedle = protocol?.trim().orEmpty()
        val hostNeedle = host?.trim().orEmpty()
        val pkgNeedle = packageName?.trim().orEmpty()
        val maxItems = limit.coerceIn(1, MAX_PACKETS)

        return snapshot.asReversed().asSequence()
            .filter { p ->
                (protoNeedle.isEmpty() || protoNeedle.equals("all", ignoreCase = true) || p.protocol.equals(protoNeedle, ignoreCase = true)) &&
                    (hostNeedle.isEmpty() || p.srcIp.contains(hostNeedle, ignoreCase = true) || p.dstIp.contains(hostNeedle, ignoreCase = true)) &&
                    (port == null || port <= 0 || p.srcPort == port || p.dstPort == port) &&
                    (pkgNeedle.isEmpty() || p.packageName.contains(pkgNeedle, ignoreCase = true))
            }
            .take(maxItems)
            .toList()
    }

    fun getFlowById(id: Long): CapturedHttpFlow? {
        synchronized(bufferLock) {
            return flowRing.firstOrNull { it.id == id }
        }
    }

    fun resolvePackageUid(context: Context, packageName: String): Int {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return -1
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(trimmed, PackageManager.ApplicationInfoFlags.of(0L)).uid
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(trimmed, 0).uid
            }
        }.getOrDefault(-1)
    }

    /**
     * Converts a host-side path under `<filesDir>/minis-global/shared/...` to its
     * sandbox guest path `/var/minis/shared/...` for AI agent tools.
     */
    fun toGuestPath(hostPath: String?): String? {
        if (hostPath.isNullOrBlank()) return null
        val marker = "/$SHARED_RELATIVE_PREFIX/"
        val idx = hostPath.indexOf(marker)
        if (idx < 0) return hostPath
        return GUEST_SHARED_PREFIX + "/" + hostPath.substring(idx + marker.length)
    }

    private fun recordPacket(packet: CapturedPacket) {
        val count = totalPacketCount.incrementAndGet()
        val snapshot = synchronized(bufferLock) {
            if (packetRing.size >= MAX_PACKETS) {
                packetRing.removeFirst()
            }
            packetRing.addLast(packet)
            packetRing.toList()
        }
        _state.value = _state.value.copy(
            packetCount = count,
            packets = snapshot,
        )
    }

    private fun recordFlow(flow: CapturedHttpFlow) {
        val count = totalFlowCount.incrementAndGet()
        val snapshot = synchronized(bufferLock) {
            if (flowRing.size >= MAX_FLOWS) {
                flowRing.removeFirst()
            }
            flowRing.addLast(flow)
            flowRing.toList()
        }
        synchronized(flowFileLock) {
            runCatching {
                flowWriter?.apply {
                    write(flow.toJson().toString())
                    newLine()
                    flush()
                }
            }
        }
        _state.value = _state.value.copy(
            flowCount = count,
            flows = snapshot,
        )
    }

    private fun ensureActiveSessionDir(context: Context): Pair<String, File> {
        val current = _state.value
        val existingId = current.sessionId
        val existingDir = current.sessionDir?.let { File(it) }
        if ((current.pcapRunning || current.mitmRunning) && existingId != null && existingDir != null && existingDir.exists()) {
            return existingId to existingDir
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val sessionId = "cap-$stamp"
        val capturesRoot = File(context.filesDir, "$SHARED_RELATIVE_PREFIX/captures")
        val dir = File(capturesRoot, sessionId).apply { mkdirs() }
        return sessionId to dir
    }

    private fun openFlowWriter(file: File) {
        synchronized(flowFileLock) {
            closeFlowWriter()
            file.parentFile?.mkdirs()
            flowWriter = BufferedWriter(FileWriter(file, true))
        }
    }

    private fun closeFlowWriter() {
        synchronized(flowFileLock) {
            runCatching { flowWriter?.flush() }
            runCatching { flowWriter?.close() }
            flowWriter = null
        }
    }

    private fun resolveEffectiveUid(context: Context, packageName: String, explicitUid: Int): Int {
        if (explicitUid >= 0) return explicitUid
        if (packageName.isBlank()) return -1
        return resolvePackageUid(context, packageName)
    }

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("PacketCaptureManager.init(context) must be called first")
}
