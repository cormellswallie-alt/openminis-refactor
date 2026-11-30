package com.openminis.app.tools

import android.content.Context
import com.openminis.app.capture.CaptureMode
import com.openminis.app.capture.MitmCaptureConfig
import com.openminis.app.capture.MitmProxyServer
import com.openminis.app.capture.PacketCaptureManager
import com.openminis.app.capture.PacketCapturePrefs
import com.openminis.app.capture.PacketCaptureSettings
import com.openminis.app.capture.PcapCaptureConfig
import com.openminis.app.sandbox.root.RootSandboxManager
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Built-in agent tool (`packet_capture`) for real root-level L3/L4 PCAP
 * capture and transparent L7 HTTP/HTTPS MITM traffic inspection.
 *
 * Designed for high first-try reliability with LLM tool callers:
 * - Supports one-shot `capture` (start -> wait duration_sec -> stop -> return summary) in a single turn.
 * - Accepts natural action & parameter aliases (e.g. `start`, `flows`, `packets`, `interface`, `package`, `duration`, `ports: "80,443"`).
 * - Automatically restarts active captures when re-started with new parameters instead of failing with "already running".
 * - Automatically installs the system Root CA before MITM when configured.
 */
object PacketCaptureTool {

    const val NAME = "packet_capture"

    private const val DEFAULT_ONESHOT_DURATION_SEC = 8
    private const val MAX_ONESHOT_DURATION_SEC = 60

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Control real on-device root packet capture (L3/L4 PCAP via built-in AF_PACKET capturer + L7 transparent HTTP/HTTPS MITM via iptables & system CA) without occupying Android's VPN slot.\n" +
            "FASTEST WORKFLOW (1 call): use `action='capture'` with `mode='mitm'|'pcap'|'both'` and `duration_sec=8` (1..60s) to start, wait, auto-stop (cleaning up iptables), and immediately return captured HTTP/HTTPS flows or packets.\n" +
            "CONTINUOUS WORKFLOW (when driving traffic in parallel): call `action='start_mitm'` (auto-installs system CA) or `action='start_pcap'`, trigger traffic, call `action='inspect'` (pass `flow_id` for full headers/body/cURL), and finish with `action='stop'`.\n" +
            "Re-starting while running cleanly replaces the previous capture. Artifacts are saved to `/var/minis/shared/captures/<session-id>/` (`capture.pcap`, `flows.jsonl`).",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                type = "string",
                description = "Concise 5-10 word summary shown to the user (use the user's language).",
            ),
            "action" to AgentToolParam(
                type = "string",
                description = "Operation: 'capture' (recommended one-shot: start + wait duration_sec + stop + return results), 'start' (background start using `mode`), 'start_pcap', 'start_mitm', 'inspect', 'stop', 'status', 'interfaces', 'install_ca', 'uninstall_ca', 'clear'. Defaults to 'status' (or 'inspect' if flow_id/query given).",
                enumValues = listOf(
                    "capture",
                    "start",
                    "start_pcap",
                    "start_mitm",
                    "inspect",
                    "stop",
                    "status",
                    "interfaces",
                    "install_ca",
                    "uninstall_ca",
                    "clear",
                ),
            ),
            "mode" to AgentToolParam(
                type = "string",
                description = "For 'capture', 'start', or 'stop': 'mitm' (HTTP/HTTPS decryption), 'pcap' (raw L3/L4 packets), 'both', or 'all'.",
                enumValues = listOf("mitm", "pcap", "both", "all"),
            ),
            "duration_sec" to AgentToolParam(
                type = "integer",
                description = "Capture duration in seconds. For 'capture': waits 1..60s (default: 8) then auto-stops and returns results. For 'start_pcap': auto-stops PCAP after N seconds.",
            ),
            "iface" to AgentToolParam(
                type = "string",
                description = "For PCAP: network interface (default: 'any', e.g. 'wlan0', 'rmnet_data0', 'tun0', 'lo').",
            ),
            "port" to AgentToolParam(
                type = "integer",
                description = "For PCAP or packet inspect: filter by TCP/UDP port (e.g. 443, 80, 53).",
            ),
            "ports" to AgentToolParam(
                type = "array",
                description = "For MITM: TCP destination ports to transparently intercept (default: [80, 443]; CSV string like '80,443,8080' also accepted).",
                items = AgentToolParam(type = "integer", description = "TCP port number (1-65535)."),
            ),
            "host" to AgentToolParam(
                type = "string",
                description = "Filter by IP address or domain/hostname substring (for both PCAP and HTTP flow inspect).",
            ),
            "protocol" to AgentToolParam(
                type = "string",
                description = "For PCAP or packet inspect: 'all', 'tcp', 'udp', 'icmp', 'arp', or 'dns' (maps to UDP port 53).",
            ),
            "bpf_filter" to AgentToolParam(
                type = "string",
                description = "Optional BPF filter for PCAP (simple expressions like 'tcp port 443' auto-translate to the built-in capturer when tcpdump is absent).",
            ),
            "package_name" to AgentToolParam(
                type = "string",
                description = "Filter traffic to a specific Android app package name (e.g. 'com.android.chrome'). Most accurate in MITM mode (kernel iptables uid-owner).",
            ),
            "max_packets" to AgentToolParam(
                type = "integer",
                description = "For PCAP: maximum packets before auto-stop (default: 5000).",
            ),
            "target" to AgentToolParam(
                type = "string",
                description = "For 'inspect': 'flows', 'packets', or 'flow_detail'. Auto-detected if omitted.",
                enumValues = listOf("flows", "packets", "flow_detail"),
            ),
            "flow_id" to AgentToolParam(
                type = "integer",
                description = "For 'inspect': numeric HTTP flow ID to inspect full request/response headers, body preview, and cURL.",
            ),
            "method" to AgentToolParam(
                type = "string",
                description = "For 'inspect' (flows): HTTP method filter (e.g. 'GET', 'POST').",
            ),
            "status_code" to AgentToolParam(
                type = "integer",
                description = "For 'inspect' (flows): HTTP status code filter (e.g. 200, 404, 500).",
            ),
            "query" to AgentToolParam(
                type = "string",
                description = "For 'inspect' (flows): substring search across URL, headers, and body previews.",
            ),
            "limit" to AgentToolParam(
                type = "integer",
                description = "For 'inspect' / 'capture': max entries to return (default: 30, max: 100).",
            ),
        ),
        required = listOf("tool_title"),
        propertyOrdering = listOf(
            "tool_title", "action", "mode", "duration_sec", "package_name", "host",
            "ports", "port", "iface", "protocol", "bpf_filter", "max_packets",
            "target", "flow_id", "method", "status_code", "query", "limit",
        ),
    )

    internal data class NormalizedCall(
        val action: String,
        val implicitMode: String? = null,
        val implicitTarget: String? = null,
    )

    fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult =
        execute(argsJson, context)

    fun execute(argsJson: String, context: Context): ToolExecutionResult {
        val args = parseArgsLenient(argsJson)
            ?: return ToolExecutionResult(
                "Error: invalid JSON arguments for packet_capture. Pass a JSON object such as {\"tool_title\":\"Capture HTTPS\",\"action\":\"capture\",\"mode\":\"mitm\",\"duration_sec\":8}.",
                false,
                toolTitle = NAME,
            )
        val toolTitle = parseStringFlexible(args, listOf("tool_title", "title"), NAME).ifBlank { NAME }
        val prefs = PacketCapturePrefs.load(context)
        if (!prefs.toolEnabled) {
            return ToolExecutionResult(
                "Error: packet_capture tool is disabled in Settings → Permissions → Real Packet Capture Settings.",
                false,
                toolTitle = toolTitle,
            )
        }

        val normalized = normalizeAction(args)
        PacketCaptureManager.init(context)

        return when (normalized.action) {
            "status" -> handleStatus(toolTitle, prefs)
            "interfaces" -> handleInterfaces(toolTitle)
            "install_ca" -> handleInstallCa(toolTitle)
            "uninstall_ca" -> handleUninstallCa(toolTitle)
            "clear" -> handleClear(toolTitle)
            "capture" -> handleOneShotCapture(args, toolTitle, prefs, normalized.implicitMode)
            "start" -> handleUnifiedStart(args, toolTitle, prefs, normalized.implicitMode)
            "start_pcap" -> handleStartPcap(args, toolTitle, prefs)
            "start_mitm" -> handleStartMitm(args, toolTitle, prefs)
            "stop" -> handleStop(args, toolTitle, normalized.implicitMode)
            "inspect" -> handleInspect(args, toolTitle, normalized.implicitTarget)
            else -> ToolExecutionResult(
                output = "Error: unknown action '${normalized.action}'. Supported actions: capture, start, start_pcap, start_mitm, inspect, stop, status, interfaces, install_ca, uninstall_ca, clear.",
                success = false,
                toolTitle = toolTitle,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Action Handlers
    // -------------------------------------------------------------------------

    private fun handleStatus(
        toolTitle: String,
        prefs: PacketCaptureSettings,
    ): ToolExecutionResult {
        val s = PacketCaptureManager.refreshStatus()
        val (backend, note, rawCount) = PacketCaptureManager.getLastPcapDiagnostics()
        val guestPcap = PacketCaptureManager.toGuestPath(s.pcapPath)
        val guestFlows = PacketCaptureManager.toGuestPath(s.flowsPath)
        val guestDir = PacketCaptureManager.toGuestPath(s.sessionDir)

        val out = buildString {
            appendLine("=== Packet Capture Status ===")
            appendLine("Root active: ${RootSandboxManager.isRootActive}")
            appendLine("Configured defaults: mode=${prefs.defaultMode}, iface=${prefs.defaultInterface}, mitmPorts=${prefs.defaultMitmPorts.joinToString(",")}, package=${prefs.defaultPackageFilter.ifBlank { "all" }}, maxPackets=${prefs.defaultMaxPackets}, autoInstallCa=${prefs.autoInstallCaOnMitm}")
            appendLine("PCAP running: ${s.pcapRunning} (matched packets: ${s.packetCount}, raw observed: $rawCount, backend: $backend)")
            appendLine("MITM running: ${s.mitmRunning} (HTTP/TLS flows: ${s.flowCount})")
            if (s.activeMitmConfig != null) {
                appendLine("MITM proxy port: 127.0.0.1:${s.activeMitmConfig.proxyPort}, redirected ports: ${s.activeMitmConfig.ports}")
            }
            if (s.activePcapConfig != null) {
                appendLine("PCAP config: iface=${s.activePcapConfig.iface}, proto=${s.activePcapConfig.protocol}, port=${s.activePcapConfig.port}, host='${s.activePcapConfig.host}'")
            }
            if (note.isNotBlank()) appendLine("PCAP note: $note")
            appendLine("CA generated: ${s.caStatus.caGenerated}, installed in system: ${s.caStatus.installedInSystem} (${s.caStatus.certHash.ifEmpty { "none" }})")
            if (s.caStatus.detail.isNotEmpty()) appendLine("CA detail: ${s.caStatus.detail}")
            if (s.sessionId != null) appendLine("Session ID: ${s.sessionId}")
            if (guestDir != null) appendLine("Sandbox capture dir: $guestDir")
            if (guestPcap != null) appendLine("PCAP file: $guestPcap")
            if (guestFlows != null) appendLine("Flows JSONL: $guestFlows")
            if (!s.lastError.isNullOrBlank()) appendLine("Last error: ${s.lastError}")
        }.trimEnd()

        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    private fun handleInterfaces(toolTitle: String): ToolExecutionResult {
        val ifaces = PacketCaptureManager.listInterfaces()
        val out = buildString {
            appendLine("Network interfaces (${ifaces.size}):")
            if (ifaces.isEmpty()) {
                appendLine("  (none detected)")
            } else {
                for (i in ifaces) {
                    val stateLabel = if (i.isUp) "UP" else "DOWN"
                    val addrList = if (i.addresses.isEmpty()) "no addr" else i.addresses.joinToString(", ")
                    appendLine("  - ${i.name} [$stateLabel]: $addrList")
                }
            }
        }.trimEnd()
        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    private fun handleInstallCa(toolTitle: String): ToolExecutionResult {
        val status = PacketCaptureManager.installSystemCa()
        val out = buildString {
            appendLine("System CA install: ${if (status.installedInSystem) "SUCCESS" else "FAILED"}")
            appendLine("Hash: ${status.certHash}")
            appendLine("Method: ${status.installMethod.ifEmpty { "n/a" }}")
            appendLine("Cert path: ${status.certPath}")
            appendLine("Detail: ${status.detail}")
        }.trimEnd()
        return ToolExecutionResult(out, status.installedInSystem, toolTitle = toolTitle)
    }

    private fun handleUninstallCa(toolTitle: String): ToolExecutionResult {
        val status = PacketCaptureManager.uninstallSystemCa()
        val out = buildString {
            appendLine("System CA uninstall: ${if (!status.installedInSystem) "SUCCESS" else "INCOMPLETE"}")
            appendLine("Detail: ${status.detail}")
        }.trimEnd()
        return ToolExecutionResult(out, !status.installedInSystem, toolTitle = toolTitle)
    }

    private fun handleClear(toolTitle: String): ToolExecutionResult {
        PacketCaptureManager.clearCaptured()
        return ToolExecutionResult("Cleared in-memory captured packets and HTTP/TLS flows.", true, toolTitle = toolTitle)
    }

    /**
     * One-shot timed capture: starts the requested mode (MITM / PCAP / BOTH), waits
     * `duration_sec` (default 8s, max 60s), cleanly stops capture (removing iptables rules),
     * and returns the captured flows and/or packets in a single tool turn.
     */
    private fun handleOneShotCapture(
        args: JSONObject,
        toolTitle: String,
        prefs: PacketCaptureSettings,
        implicitMode: String?,
    ): ToolExecutionResult {
        val mode = resolveEffectiveMode(args, prefs, implicitMode)
        val durationSec = parseIntFlexible(
            args,
            listOf("duration_sec", "duration", "seconds", "timeout", "time"),
            DEFAULT_ONESHOT_DURATION_SEC,
        ).coerceIn(1, MAX_ONESHOT_DURATION_SEC)

        val runPcap = mode == "pcap" || mode == "both"
        val runMitm = mode == "mitm" || mode == "both"
        val notes = mutableListOf<String>()
        var caWarning: String? = null

        if (runMitm) {
            val autoCa = parseBoolFlexible(args, listOf("auto_ca", "install_ca"), prefs.autoInstallCaOnMitm)
            if (autoCa && !PacketCaptureManager.refreshStatus().caStatus.installedInSystem) {
                val caRes = PacketCaptureManager.installSystemCa()
                if (caRes.installedInSystem) {
                    notes += "Auto-installed OpenMinis Root CA (${caRes.certHash})"
                } else {
                    caWarning = "Auto-install CA failed: ${caRes.detail}"
                }
            }
            val mitmConfig = buildMitmConfig(args, prefs)
            val mitmRes = PacketCaptureManager.startMitm(mitmConfig, replaceIfRunning = true)
            if (mitmRes.isFailure) {
                return ToolExecutionResult(
                    "Failed to start MITM capture: ${mitmRes.exceptionOrNull()?.message}",
                    false,
                    toolTitle = toolTitle,
                )
            }
        }

        if (runPcap) {
            val pcapConfig = buildPcapConfig(args, prefs, overrideDurationSec = durationSec)
            val pcapRes = PacketCaptureManager.startPcap(pcapConfig, replaceIfRunning = true)
            if (pcapRes.isFailure) {
                if (runMitm) PacketCaptureManager.stopMitm()
                return ToolExecutionResult(
                    "Failed to start PCAP capture: ${pcapRes.exceptionOrNull()?.message}",
                    false,
                    toolTitle = toolTitle,
                )
            }
        }

        // Wait for the capture window (early return if PCAP hits max_packets when running PCAP-only).
        val waitMs = durationSec * 1000L
        if (runPcap && !runMitm) {
            PacketCaptureManager.awaitPcapFinish(waitMs + 1500L)
        } else {
            runCatching { Thread.sleep(waitMs) }
        }

        val finalState = when {
            runMitm && runPcap -> PacketCaptureManager.stopAll()
            runMitm -> PacketCaptureManager.stopMitm()
            else -> PacketCaptureManager.stopPcap()
        }

        val limit = parseIntFlexible(args, listOf("limit", "max_results"), 30).coerceIn(1, 100)
        val host = parseStringFlexible(args, listOf("host", "domain", "hostname", "ip"), "").ifBlank { null }
        val pkg = parseStringFlexible(args, listOf("package_name", "package", "app", "pkg", "app_package"), "").ifBlank { null }
        val (backend, pcapNote, rawCount) = PacketCaptureManager.getLastPcapDiagnostics()

        val out = buildString {
            appendLine("=== One-Shot Capture Complete (mode=$mode, duration=${durationSec}s) ===")
            if (finalState.sessionId != null) appendLine("Session: ${finalState.sessionId}")
            for (n in notes) appendLine("Note: $n")
            if (pcapNote.isNotBlank()) appendLine("PCAP backend ($backend): $pcapNote")
            if (caWarning != null) appendLine("WARNING: $caWarning")
            if (runMitm && !finalState.caStatus.installedInSystem) {
                appendLine("WARNING: System Root CA is not installed; HTTPS clients may fail TLS validation unless action='install_ca' succeeds.")
            }

            if (runMitm) {
                val method = parseStringFlexible(args, listOf("method", "http_method"), "").ifBlank { null }
                val statusCode = parseIntFlexible(args, listOf("status_code", "status", "code"), 0).takeIf { it > 0 }
                val query = parseStringFlexible(args, listOf("query", "search", "keyword", "url"), "").ifBlank { null }
                val flows = PacketCaptureManager.queryFlows(
                    host = host,
                    method = method,
                    status = statusCode,
                    packageName = pkg,
                    query = query,
                    limit = limit,
                )
                val guestFlows = PacketCaptureManager.toGuestPath(finalState.flowsPath)
                appendLine()
                appendLine("HTTP/TLS flows: showing ${flows.size} of ${finalState.flowCount} total")
                if (guestFlows != null) appendLine("Flows JSONL: $guestFlows")
                if (flows.isEmpty()) {
                    appendLine("  (no HTTP/HTTPS flows captured during this ${durationSec}s window — ensure target traffic occurred during capture; apps already running before CA install may need a restart, or apps using certificate pinning/non-80/443 ports will appear in PCAP mode)")
                } else {
                    for (f in flows) {
                        val appPart = if (f.packageName.isNotEmpty()) " [${f.packageName}]" else ""
                        val errPart = if (!f.error.isNullOrBlank()) " ERR=${f.error.take(60)}" else ""
                        appendLine("  #${f.id} ${f.method} ${f.statusCode} ${f.durationMs}ms (${f.responseBytes}B)$appPart ${f.url}$errPart")
                    }
                    appendLine("Tip: call action='inspect', flow_id=<id> to read full headers, bodies, and cURL.")
                }
            }

            if (runPcap) {
                val proto = normalizeProtocol(parseStringFlexible(args, listOf("protocol", "proto"), "")).first.takeIf { it != "all" }
                val port = parseIntFlexible(args, listOf("port"), 0).takeIf { it > 0 }
                val packets = PacketCaptureManager.queryPackets(
                    protocol = proto,
                    host = host,
                    port = port,
                    packageName = pkg,
                    limit = limit,
                )
                val guestPcap = PacketCaptureManager.toGuestPath(finalState.pcapPath)
                appendLine()
                appendLine("Raw PCAP packets: showing ${packets.size} of ${finalState.packetCount} matched ($rawCount raw observed)")
                if (guestPcap != null) appendLine("PCAP file: $guestPcap")
                if (packets.isEmpty()) {
                    appendLine(buildEmptyPcapHint(rawCount, pkg, host, finalState.lastError))
                } else {
                    for (p in packets) {
                        appendLine("  " + formatPacketLine(p))
                    }
                }
            }
            if (!finalState.lastError.isNullOrBlank()) {
                appendLine("Last error: ${finalState.lastError}")
            }
        }.trimEnd()

        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    private fun handleUnifiedStart(
        args: JSONObject,
        toolTitle: String,
        prefs: PacketCaptureSettings,
        implicitMode: String?,
    ): ToolExecutionResult {
        val mode = resolveEffectiveMode(args, prefs, implicitMode)
        return when (mode) {
            "pcap" -> handleStartPcap(args, toolTitle, prefs)
            "mitm" -> handleStartMitm(args, toolTitle, prefs)
            else -> {
                val mitmResult = handleStartMitm(args, toolTitle, prefs)
                if (!mitmResult.success) return mitmResult
                val pcapResult = handleStartPcap(args, toolTitle, prefs)
                if (!pcapResult.success) {
                    return ToolExecutionResult(
                        "${mitmResult.output}\n\nNote: PCAP companion start failed: ${pcapResult.output}",
                        true,
                        toolTitle = toolTitle,
                    )
                }
                ToolExecutionResult(
                    "${mitmResult.output}\n\n${pcapResult.output}",
                    true,
                    toolTitle = toolTitle,
                )
            }
        }
    }

    private fun handleStartPcap(
        args: JSONObject,
        toolTitle: String,
        prefs: PacketCaptureSettings,
    ): ToolExecutionResult {
        val wasRunning = PacketCaptureManager.state.value.pcapRunning
        val config = buildPcapConfig(args, prefs)
        val wait = parseBoolFlexible(args, listOf("wait", "blocking", "sync"), false)
        val res = PacketCaptureManager.startPcap(config, replaceIfRunning = true)
        return res.fold(
            onSuccess = { state ->
                if (wait && config.durationSec > 0) {
                    PacketCaptureManager.awaitPcapFinish(config.durationSec.coerceAtMost(MAX_ONESHOT_DURATION_SEC) * 1000L + 1500L)
                    PacketCaptureManager.stopPcap()
                    return handleInspect(args, toolTitle, implicitTarget = "packets")
                }
                val (backend, note, _) = PacketCaptureManager.getLastPcapDiagnostics()
                val guestPcap = PacketCaptureManager.toGuestPath(state.pcapPath)
                val out = buildString {
                    appendLine(if (wasRunning) "PCAP capture restarted with updated config." else "PCAP capture started.")
                    appendLine("Session: ${state.sessionId}, backend: $backend")
                    appendLine("Interface: ${config.iface}, protocol: ${config.protocol}, port: ${config.port}, host: '${config.host}', maxPackets: ${config.maxPackets}, durationSec: ${config.durationSec}")
                    if (config.packageName.isNotBlank()) {
                        appendLine("Target app: ${config.packageName} (uid=${state.activePcapConfig?.targetUid})")
                    }
                    if (note.isNotBlank()) appendLine("Note: $note")
                    if (guestPcap != null) appendLine("PCAP output (sandbox path): $guestPcap")
                    appendLine("Next: trigger traffic, then call action='inspect' (target='packets') and action='stop' when done. (Or use action='capture', duration_sec=8 to capture & inspect in one call.)")
                }.trimEnd()
                ToolExecutionResult(out, true, toolTitle = toolTitle)
            },
            onFailure = { e ->
                ToolExecutionResult("Failed to start PCAP capture: ${e.message}", false, toolTitle = toolTitle)
            },
        )
    }

    private fun handleStartMitm(
        args: JSONObject,
        toolTitle: String,
        prefs: PacketCaptureSettings,
    ): ToolExecutionResult {
        val wasRunning = PacketCaptureManager.state.value.mitmRunning
        val autoCa = parseBoolFlexible(args, listOf("auto_ca", "install_ca"), prefs.autoInstallCaOnMitm)
        var autoCaNote: String? = null
        if (autoCa && !PacketCaptureManager.refreshStatus().caStatus.installedInSystem) {
            val caRes = PacketCaptureManager.installSystemCa()
            autoCaNote = if (caRes.installedInSystem) {
                "Auto-installed OpenMinis Root CA (${caRes.certHash}, ${caRes.installMethod})"
            } else {
                "Auto-install CA failed: ${caRes.detail}"
            }
        }
        val config = buildMitmConfig(args, prefs)
        val res = PacketCaptureManager.startMitm(config, replaceIfRunning = true)
        return res.fold(
            onSuccess = { state ->
                val guestFlows = PacketCaptureManager.toGuestPath(state.flowsPath)
                val out = buildString {
                    appendLine(if (wasRunning) "Transparent HTTP/HTTPS MITM capture restarted with updated config." else "Transparent HTTP/HTTPS MITM capture started.")
                    appendLine("Session: ${state.sessionId}")
                    appendLine("Proxy listening on: 127.0.0.1:${state.activeMitmConfig?.proxyPort}")
                    appendLine("Redirected TCP ports: ${state.activeMitmConfig?.ports} (UDP/443 QUIC fallback active when 443 included)")
                    if (config.packageName.isNotBlank()) {
                        appendLine("Target app: ${config.packageName} (uid=${state.activeMitmConfig?.targetUid})")
                    }
                    if (autoCaNote != null) appendLine("CA: $autoCaNote")
                    if (!state.caStatus.installedInSystem) {
                        appendLine("WARNING: OpenMinis Root CA is not installed in the system trust store yet. Run action='install_ca' for HTTPS decryption.")
                    }
                    if (guestFlows != null) appendLine("Flows JSONL (sandbox path): $guestFlows")
                    appendLine("Next: trigger HTTP/HTTPS traffic, then call action='inspect' (target='flows') and action='stop' to clean up iptables rules.")
                }.trimEnd()
                ToolExecutionResult(out, true, toolTitle = toolTitle)
            },
            onFailure = { e ->
                ToolExecutionResult("Failed to start MITM capture: ${e.message}", false, toolTitle = toolTitle)
            },
        )
    }

    private fun handleStop(
        args: JSONObject,
        toolTitle: String,
        implicitMode: String?,
    ): ToolExecutionResult {
        val rawMode = parseStringFlexible(args, listOf("mode", "target"), implicitMode ?: "all")
        val mode = normalizeMode(rawMode)
        val state = when (mode) {
            "pcap" -> PacketCaptureManager.stopPcap()
            "mitm" -> PacketCaptureManager.stopMitm()
            else -> PacketCaptureManager.stopAll()
        }
        val guestPcap = PacketCaptureManager.toGuestPath(state.pcapPath)
        val guestFlows = PacketCaptureManager.toGuestPath(state.flowsPath)
        val out = buildString {
            appendLine("Capture stopped (mode=$mode; iptables NAT/QUIC rules cleaned).")
            appendLine("PCAP running: ${state.pcapRunning}, total packets: ${state.packetCount}")
            appendLine("MITM running: ${state.mitmRunning}, total flows: ${state.flowCount}")
            if (guestPcap != null) appendLine("PCAP file: $guestPcap")
            if (guestFlows != null) appendLine("Flows JSONL: $guestFlows")
        }.trimEnd()
        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    private fun handleInspect(
        args: JSONObject,
        toolTitle: String,
        implicitTarget: String? = null,
    ): ToolExecutionResult {
        val flowId = parseLongFlexible(args, listOf("flow_id", "id", "flow"), -1L)
        val targetArg = parseStringFlexible(args, listOf("target", "type", "view", "mode"), implicitTarget.orEmpty())
            .trim()
            .lowercase(Locale.US)
        val st = PacketCaptureManager.state.value
        val target = when {
            flowId > 0L || targetArg in setOf("flow_detail", "detail", "flow") -> "flow_detail"
            targetArg in setOf("packets", "packet", "pcap", "raw") -> "packets"
            targetArg in setOf("flows", "http", "https", "mitm", "requests") -> "flows"
            else -> if (st.flowCount > 0L || st.mitmRunning) "flows" else "packets"
        }

        if (target == "flow_detail") {
            if (flowId <= 0L) {
                return ToolExecutionResult("Error: 'flow_id' (positive integer) is required for flow detail inspection.", false, toolTitle = toolTitle)
            }
            val flow = PacketCaptureManager.getFlowById(flowId)
                ?: return ToolExecutionResult(
                    "Flow #$flowId not found in ring buffer (total captured flows: ${st.flowCount}). Call action='inspect', target='flows' to see available flow IDs.",
                    false,
                    toolTitle = toolTitle,
                )

            val out = buildString {
                appendLine("=== Flow #${flow.id} ===")
                appendLine("${flow.method} ${flow.url}")
                appendLine("Status: ${flow.statusCode} ${flow.statusReason} (${flow.durationMs}ms)")
                appendLine("Size: req=${flow.requestBytes}B, resp=${flow.responseBytes}B")
                if (flow.packageName.isNotEmpty() || flow.uid >= 0) {
                    appendLine("App: ${flow.packageName.ifEmpty { "unknown" }} (uid=${flow.uid})")
                }
                if (!flow.error.isNullOrBlank()) {
                    appendLine("Error: ${flow.error}")
                }
                appendLine("\n--- Request Headers (${flow.requestHeaders.size}) ---")
                flow.requestHeaders.forEach { (k, v) -> appendLine("$k: $v") }
                if (flow.requestBodyPreview.isNotEmpty()) {
                    appendLine("\n--- Request Body Preview ---")
                    appendLine(flow.requestBodyPreview.take(4000))
                }
                appendLine("\n--- Response Headers (${flow.responseHeaders.size}) ---")
                flow.responseHeaders.forEach { (k, v) -> appendLine("$k: $v") }
                if (flow.responseBodyPreview.isNotEmpty()) {
                    appendLine("\n--- Response Body Preview ---")
                    appendLine(flow.responseBodyPreview.take(8000))
                }
                if (flow.scheme == "http" || flow.scheme == "https") {
                    appendLine("\n--- cURL ---")
                    appendLine(MitmProxyServer.formatAsCurl(flow))
                }
            }.trimEnd()
            return ToolExecutionResult(out, true, toolTitle = toolTitle)
        }

        val limit = parseIntFlexible(args, listOf("limit", "max_results", "count"), 30).coerceIn(1, 100)
        val host = parseStringFlexible(args, listOf("host", "domain", "hostname", "ip"), "").ifBlank { null }
        val pkg = parseStringFlexible(args, listOf("package_name", "package", "app", "pkg", "app_package"), "").ifBlank { null }

        if (target == "packets") {
            val (normProto, implicitDnsPort) = normalizeProtocol(parseStringFlexible(args, listOf("protocol", "proto"), ""))
            val proto = normProto.takeIf { it != "all" }
            val port = parseIntFlexible(args, listOf("port"), implicitDnsPort).takeIf { it > 0 }
            val packets = PacketCaptureManager.queryPackets(
                protocol = proto,
                host = host,
                port = port,
                packageName = pkg,
                limit = limit,
            )
            val (_, _, rawCount) = PacketCaptureManager.getLastPcapDiagnostics()
            val guestPcap = PacketCaptureManager.toGuestPath(st.pcapPath)
            val out = buildString {
                appendLine("Captured packets (showing ${packets.size} of ${st.packetCount} matched, $rawCount raw observed, pcapRunning=${st.pcapRunning}):")
                if (guestPcap != null) appendLine("PCAP file: $guestPcap")
                if (packets.isEmpty()) {
                    appendLine(buildEmptyPcapHint(rawCount, pkg, host, st.lastError))
                } else {
                    for (p in packets) {
                        appendLine(formatPacketLine(p))
                    }
                }
            }.trimEnd()
            return ToolExecutionResult(out, true, toolTitle = toolTitle)
        }

        val method = parseStringFlexible(args, listOf("method", "http_method"), "").ifBlank { null }
        val statusCode = parseIntFlexible(args, listOf("status_code", "status", "code"), 0).takeIf { it > 0 }
        val query = parseStringFlexible(args, listOf("query", "search", "keyword", "url"), "").ifBlank { null }
        val flows = PacketCaptureManager.queryFlows(
            host = host,
            method = method,
            status = statusCode,
            packageName = pkg,
            query = query,
            limit = limit,
        )
        val guestFlows = PacketCaptureManager.toGuestPath(st.flowsPath)
        val out = buildString {
            appendLine("Captured HTTP/TLS flows (showing ${flows.size} of total ${st.flowCount}, mitmRunning=${st.mitmRunning}):")
            if (guestFlows != null) appendLine("Flows JSONL: $guestFlows")
            if (flows.isEmpty()) {
                appendLine(buildEmptyFlowsHint(st, host, pkg, query))
            } else {
                for (f in flows) {
                    val appPart = if (f.packageName.isNotEmpty()) " [${f.packageName}]" else ""
                    val errPart = if (!f.error.isNullOrBlank()) " ERR=${f.error.take(60)}" else ""
                    appendLine("#${f.id} ${f.method} ${f.statusCode} ${f.durationMs}ms (${f.responseBytes}B)$appPart ${f.url}$errPart")
                }
                appendLine("Tip: pass action='inspect', flow_id=<id> to view full headers, bodies, and cURL.")
            }
        }.trimEnd()
        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    // -------------------------------------------------------------------------
    // Config Builders & Formatting Helpers
    // -------------------------------------------------------------------------

    private fun buildPcapConfig(
        args: JSONObject,
        prefs: PacketCaptureSettings,
        overrideDurationSec: Int? = null,
    ): PcapCaptureConfig {
        val rawProto = parseStringFlexible(args, listOf("protocol", "proto"), "all")
        val (normProto, implicitDnsPort) = normalizeProtocol(rawProto)
        val explicitPort = parseIntFlexible(args, listOf("port"), 0).coerceAtLeast(0)
        val effectivePort = if (explicitPort > 0) explicitPort else implicitDnsPort
        val duration = overrideDurationSec ?: parseIntFlexible(
            args,
            listOf("duration_sec", "duration", "seconds", "timeout", "time"),
            0,
        ).coerceAtLeast(0)
        val maxPackets = parseIntFlexible(
            args,
            listOf("max_packets", "count", "max_count", "packet_count"),
            prefs.defaultMaxPackets,
        ).coerceAtLeast(0)

        return PcapCaptureConfig(
            iface = parseStringFlexible(args, listOf("iface", "interface", "dev", "device", "nic"), "").ifBlank { prefs.defaultInterface },
            port = effectivePort,
            host = parseStringFlexible(args, listOf("host", "domain", "hostname", "ip"), ""),
            protocol = normProto,
            bpfFilter = parseStringFlexible(args, listOf("bpf_filter", "bpf", "filter"), ""),
            packageName = parseStringFlexible(args, listOf("package_name", "package", "app", "pkg", "app_package"), "")
                .ifBlank { prefs.defaultPackageFilter },
            maxPackets = maxPackets,
            durationSec = duration,
        )
    }

    private fun buildMitmConfig(
        args: JSONObject,
        prefs: PacketCaptureSettings,
    ): MitmCaptureConfig {
        val ports = parsePortsFlexible(args, prefs.defaultMitmPorts)
        val pkg = parseStringFlexible(args, listOf("package_name", "package", "app", "pkg", "app_package"), "")
            .ifBlank { prefs.defaultPackageFilter }
        return MitmCaptureConfig(
            ports = ports,
            packageName = pkg,
        )
    }

    private fun resolveEffectiveMode(
        args: JSONObject,
        prefs: PacketCaptureSettings,
        implicitMode: String?,
    ): String {
        val raw = parseStringFlexible(args, listOf("mode", "type"), implicitMode.orEmpty())
        if (raw.isNotBlank()) return normalizeMode(raw)
        if (args.has("ports")) return "mitm"
        if (args.has("bpf_filter") || args.has("bpf") || args.has("iface") || args.has("interface") || args.has("protocol") || args.has("proto")) {
            return "pcap"
        }
        return when (prefs.defaultMode) {
            CaptureMode.PCAP -> "pcap"
            CaptureMode.MITM -> "mitm"
            CaptureMode.BOTH -> "both"
        }
    }

    private fun formatPacketLine(p: com.openminis.app.capture.CapturedPacket): String {
        val src = if (p.srcPort > 0) "${p.srcIp}:${p.srcPort}" else p.srcIp
        val dst = if (p.dstPort > 0) "${p.dstIp}:${p.dstPort}" else p.dstIp
        val flagsPart = if (p.flags.isNotEmpty()) " [${p.flags}]" else ""
        val pkgPart = if (p.packageName.isNotEmpty()) " app=${p.packageName}" else ""
        val previewPart = if (p.preview.isNotEmpty()) " | ${p.preview.take(60)}" else ""
        return "#${p.seq} [${p.iface}/${p.direction}] ${p.protocol} $src -> $dst ${p.length}B$flagsPart$pkgPart$previewPart"
    }

    private fun buildEmptyPcapHint(
        rawCount: Long,
        pkg: String?,
        host: String?,
        lastError: String?,
    ): String = buildString {
        append("  (0 packets matched")
        if (rawCount > 0L) append(" out of $rawCount raw packets observed")
        append(".")
        if (!lastError.isNullOrBlank()) append(" Last error: $lastError.")
        if (!pkg.isNullOrBlank() && rawCount > 0L) {
            append(" For reliable per-app filtering, prefer MITM mode (kernel iptables uid-owner) or omit package_name.")
        } else if (!host.isNullOrBlank() && rawCount > 0L) {
            append(" Check if target traffic used a different IP/CDN or omit host filter.")
        } else if (rawCount == 0L) {
            append(" Ensure capture is running while traffic occurs, or check iface='any'.")
        }
        append(")")
    }

    private fun buildEmptyFlowsHint(
        st: com.openminis.app.capture.PacketCaptureState,
        host: String?,
        pkg: String?,
        query: String?,
    ): String = buildString {
        append("  (0 HTTP/TLS flows matched.")
        if (!st.mitmRunning && st.flowCount == 0L) {
            append(" MITM is not running — call action='capture', mode='mitm', duration_sec=8 or action='start_mitm' first.")
        } else if (st.flowCount > 0L && (!host.isNullOrBlank() || !pkg.isNullOrBlank() || !query.isNullOrBlank())) {
            append(" ${st.flowCount} total flows exist; relax host/package/query filters to view them.")
        } else if (!st.caStatus.installedInSystem) {
            append(" Root CA is not installed in the system trust store; call action='install_ca' and restart target apps.")
        } else {
            append(" Ensure HTTP/HTTPS traffic was generated while MITM was active; apps using non-80/443 ports need custom 'ports'.")
        }
        if (!st.lastError.isNullOrBlank()) append(" Last error: ${st.lastError}.")
        append(")")
    }

    // -------------------------------------------------------------------------
    // Pure JVM-Testable Compatibility & Normalization Helpers
    // -------------------------------------------------------------------------

    internal fun parseArgsLenient(argsJson: String): JSONObject? {
        val trimmed = argsJson.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    internal fun normalizeAction(args: JSONObject): NormalizedCall {
        val raw = parseStringFlexible(args, listOf("action", "cmd", "command", "op", "operation"), "")
            .trim()
            .lowercase(Locale.US)
            .replace('-', '_')
            .replace(' ', '_')

        if (raw.isEmpty()) {
            return when {
                parseLongFlexible(args, listOf("flow_id", "id", "flow"), -1L) > 0L ->
                    NormalizedCall("inspect", implicitTarget = "flow_detail")
                args.has("query") || args.has("method") || args.has("status_code") || args.has("target") ->
                    NormalizedCall("inspect")
                parseIntFlexible(args, listOf("duration_sec", "duration", "seconds"), 0) > 0 ->
                    NormalizedCall("capture")
                else -> NormalizedCall("status")
            }
        }

        return when (raw) {
            "capture", "run", "sniff", "record", "one_shot", "oneshot", "quick_capture", "capture_now" ->
                NormalizedCall("capture")
            "capture_pcap", "sniff_pcap" ->
                NormalizedCall("capture", implicitMode = "pcap")
            "capture_mitm", "capture_https", "capture_http" ->
                NormalizedCall("capture", implicitMode = "mitm")
            "start", "begin", "start_capture", "enable" ->
                NormalizedCall("start")
            "start_pcap", "pcap", "raw", "tcpdump", "start_raw" ->
                NormalizedCall("start_pcap")
            "start_mitm", "mitm", "https", "http", "start_https", "start_http", "start_proxy", "proxy" ->
                NormalizedCall("start_mitm")
            "stop", "stop_all", "stop_capture", "end", "disable", "cleanup" ->
                NormalizedCall("stop", implicitMode = "all")
            "stop_pcap" ->
                NormalizedCall("stop", implicitMode = "pcap")
            "stop_mitm", "stop_proxy", "stop_https" ->
                NormalizedCall("stop", implicitMode = "mitm")
            "inspect", "read", "get", "list", "show", "query" ->
                NormalizedCall("inspect")
            "flows", "get_flows", "list_flows", "http_flows", "requests" ->
                NormalizedCall("inspect", implicitTarget = "flows")
            "packets", "get_packets", "list_packets", "pcap_packets" ->
                NormalizedCall("inspect", implicitTarget = "packets")
            "flow_detail", "detail", "get_flow", "flow", "inspect_flow" ->
                NormalizedCall("inspect", implicitTarget = "flow_detail")
            "status", "state", "info", "check" ->
                NormalizedCall("status")
            "interfaces", "ifaces", "list_interfaces", "nics", "devices", "net_interfaces" ->
                NormalizedCall("interfaces")
            "install_ca", "setup_ca", "trust_ca", "ca_install", "install_cert" ->
                NormalizedCall("install_ca")
            "uninstall_ca", "remove_ca", "ca_uninstall", "uninstall_cert" ->
                NormalizedCall("uninstall_ca")
            "clear", "reset", "flush" ->
                NormalizedCall("clear")
            else -> NormalizedCall(raw)
        }
    }

    internal fun normalizeMode(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "pcap", "raw", "l3", "l4", "tcpdump", "packets" -> "pcap"
        "mitm", "http", "https", "l7", "proxy", "flows", "tls" -> "mitm"
        "both", "all" -> "both"
        else -> "all"
    }

    /** Returns `normalizedProtocol to implicitPort` (e.g. `"dns"` -> `"udp" to 53`). */
    internal fun normalizeProtocol(raw: String): Pair<String, Int> = when (raw.trim().lowercase(Locale.US)) {
        "", "all", "any", "*" -> "all" to 0
        "tcp" -> "tcp" to 0
        "udp" -> "udp" to 0
        "dns" -> "udp" to 53
        "icmp", "icmpv6", "icmp6", "ping" -> "icmp" to 0
        "arp" -> "arp" to 0
        else -> raw.trim().lowercase(Locale.US) to 0
    }

    internal fun parseStringFlexible(
        args: JSONObject,
        keys: List<String>,
        default: String,
    ): String {
        for (key in keys) {
            if (!args.has(key) || args.isNull(key)) continue
            val v = args.opt(key)?.toString()?.trim().orEmpty()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) {
                return v
            }
        }
        return default
    }

    internal fun parseIntFlexible(
        args: JSONObject,
        keys: List<String>,
        default: Int,
    ): Int {
        for (key in keys) {
            if (!args.has(key) || args.isNull(key)) continue
            val raw = args.opt(key) ?: continue
            when (raw) {
                is Number -> return raw.toInt()
                is String -> {
                    val cleaned = raw.trim()
                        .removePrefix("#")
                        .removeSuffix("sec")
                        .removeSuffix("s")
                        .trim()
                    cleaned.toIntOrNull()?.let { return it }
                    cleaned.toDoubleOrNull()?.let { return it.toInt() }
                }
            }
        }
        return default
    }

    internal fun parseLongFlexible(
        args: JSONObject,
        keys: List<String>,
        default: Long,
    ): Long {
        for (key in keys) {
            if (!args.has(key) || args.isNull(key)) continue
            val raw = args.opt(key) ?: continue
            when (raw) {
                is Number -> return raw.toLong()
                is String -> {
                    val cleaned = raw.trim().removePrefix("#").trim()
                    cleaned.toLongOrNull()?.let { return it }
                }
            }
        }
        return default
    }

    internal fun parseBoolFlexible(
        args: JSONObject,
        keys: List<String>,
        default: Boolean,
    ): Boolean {
        for (key in keys) {
            if (!args.has(key) || args.isNull(key)) continue
            val raw = args.opt(key) ?: continue
            when (raw) {
                is Boolean -> return raw
                is Number -> return raw.toInt() != 0
                is String -> when (raw.trim().lowercase(Locale.US)) {
                    "true", "1", "yes", "on" -> return true
                    "false", "0", "no", "off" -> return false
                }
            }
        }
        return default
    }

    internal fun parsePortsFlexible(
        args: JSONObject,
        defaultPorts: List<Int> = listOf(80, 443),
    ): List<Int> {
        if (args.has("ports") && !args.isNull("ports")) {
            val raw = args.opt("ports")
            when (raw) {
                is JSONArray -> {
                    val out = mutableListOf<Int>()
                    for (i in 0 until raw.length()) {
                        val el = raw.opt(i)
                        val p = when (el) {
                            is Number -> el.toInt()
                            is String -> el.trim().toIntOrNull() ?: -1
                            else -> -1
                        }
                        if (p in 1..65535) out += p
                    }
                    if (out.isNotEmpty()) return out.distinct()
                }
                is Number -> {
                    val p = raw.toInt()
                    if (p in 1..65535) return listOf(p)
                }
                is String -> {
                    val parsed = PacketCapturePrefs.parsePortsCsv(raw)
                    if (parsed.isNotEmpty()) return parsed
                }
            }
        }
        val singlePort = parseIntFlexible(args, listOf("port"), 0)
        if (singlePort in 1..65535) return listOf(singlePort)
        return defaultPorts.ifEmpty { listOf(80, 443) }
    }
}
