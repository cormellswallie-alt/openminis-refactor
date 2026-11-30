package com.openminis.app.tools

import android.content.Context
import com.openminis.app.capture.MitmCaptureConfig
import com.openminis.app.capture.MitmProxyServer
import com.openminis.app.capture.PacketCaptureManager
import com.openminis.app.capture.PcapCaptureConfig
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.root.RootSandboxManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in agent tool (`packet_capture`) for real root-level L3/L4 PCAP
 * capture and transparent L7 HTTP/HTTPS MITM traffic inspection.
 */
object PacketCaptureTool {

    const val NAME = "packet_capture"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Control real on-device packet capture (L3/L4 PCAP via AF_PACKET/tcpdump and L7 transparent HTTP/HTTPS MITM proxy via iptables + dynamic CA) and inspect captured packets or decrypted HTTP flows. " +
            "Artifacts are written to `/var/minis/shared/captures/<session-id>/` (`capture.pcap` and `flows.jsonl`) so you can also analyze them directly with `file_read` or `shell_execute`.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                type = "string",
                description = "Concise 5-10 word summary of what this capture action does, shown to the user (use the user's language).",
            ),
            "action" to AgentToolParam(
                type = "string",
                description = "Operation to perform.",
                enumValues = listOf(
                    "status",
                    "interfaces",
                    "install_ca",
                    "uninstall_ca",
                    "start_pcap",
                    "start_mitm",
                    "stop",
                    "inspect",
                ),
            ),
            "iface" to AgentToolParam(
                type = "string",
                description = "For `start_pcap`: network interface name (default: 'any', e.g. 'wlan0', 'rmnet_data0', 'tun0').",
            ),
            "port" to AgentToolParam(
                type = "integer",
                description = "For `start_pcap` or `inspect` (packets): filter by TCP/UDP port.",
            ),
            "ports" to AgentToolParam(
                type = "array",
                description = "For `start_mitm`: list of destination TCP ports to transparently intercept (default: [80, 443]).",
                items = AgentToolParam(type = "integer", description = "TCP port number (1-65535)."),
            ),
            "host" to AgentToolParam(
                type = "string",
                description = "For `start_pcap` or `inspect`: filter by IP address or hostname substring.",
            ),
            "protocol" to AgentToolParam(
                type = "string",
                description = "For `start_pcap` or `inspect` (packets): protocol filter ('all', 'tcp', 'udp', 'icmp', 'arp').",
            ),
            "bpf_filter" to AgentToolParam(
                type = "string",
                description = "For `start_pcap`: optional tcpdump BPF filter expression (switches capture backend to tcpdump).",
            ),
            "package_name" to AgentToolParam(
                type = "string",
                description = "For `start_pcap`, `start_mitm`, or `inspect`: filter traffic to a specific Android app package name (e.g. 'com.android.chrome').",
            ),
            "max_packets" to AgentToolParam(
                type = "integer",
                description = "For `start_pcap`: maximum number of packets to capture before auto-stopping (default: 5000).",
            ),
            "duration_sec" to AgentToolParam(
                type = "integer",
                description = "For `start_pcap`: auto-stop capture after this many seconds (0 = manual stop).",
            ),
            "mode" to AgentToolParam(
                type = "string",
                description = "For `stop`: which capture subsystem to stop ('pcap', 'mitm', or 'all', default: 'all').",
                enumValues = listOf("pcap", "mitm", "both", "all"),
            ),
            "target" to AgentToolParam(
                type = "string",
                description = "For `inspect`: what to inspect ('flows', 'packets', or 'flow_detail').",
                enumValues = listOf("flows", "packets", "flow_detail"),
            ),
            "flow_id" to AgentToolParam(
                type = "integer",
                description = "For `inspect` with target='flow_detail': numeric ID of the HTTP flow to inspect in full.",
            ),
            "method" to AgentToolParam(
                type = "string",
                description = "For `inspect` (flows): filter by HTTP method (e.g. 'GET', 'POST').",
            ),
            "status_code" to AgentToolParam(
                type = "integer",
                description = "For `inspect` (flows): filter by HTTP response status code (e.g. 200, 404, 500).",
            ),
            "query" to AgentToolParam(
                type = "string",
                description = "For `inspect` (flows): substring search across URL, headers, and body previews.",
            ),
            "limit" to AgentToolParam(
                type = "integer",
                description = "For `inspect`: maximum number of entries to return (default: 30).",
            ),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf(
            "tool_title", "action", "mode", "iface", "port", "ports", "host",
            "protocol", "bpf_filter", "package_name", "max_packets", "duration_sec",
            "target", "flow_id", "method", "status_code", "query", "limit",
        ),
    )

    fun execute(argsJson: String, sessionId: String, context: Context): ToolExecutionResult =
        execute(argsJson, context)

    fun execute(argsJson: String, context: Context): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrNull()
            ?: return ToolExecutionResult("Error: invalid JSON arguments", false, toolTitle = NAME)
        val toolTitle = args.optString("tool_title", NAME).ifBlank { NAME }
        val action = args.optString("action", "").trim().lowercase()
        val prefs = com.openminis.app.capture.PacketCapturePrefs.load(context)
        if (!prefs.toolEnabled) {
            return ToolExecutionResult(
                "Error: packet_capture tool is disabled in Settings → Permissions → Real Packet Capture Settings.",
                false,
                toolTitle = toolTitle,
            )
        }

        PacketCaptureManager.init(context)

        return when (action) {
            "status" -> handleStatus(toolTitle, prefs)
            "interfaces" -> handleInterfaces(toolTitle)
            "install_ca" -> handleInstallCa(toolTitle)
            "uninstall_ca" -> handleUninstallCa(toolTitle)
            "start_pcap" -> handleStartPcap(args, toolTitle, prefs)
            "start_mitm" -> handleStartMitm(args, toolTitle, prefs)
            "stop" -> handleStop(args, toolTitle)
            "inspect" -> handleInspect(args, toolTitle)
            else -> ToolExecutionResult(
                output = "Error: unknown action '$action'. Supported actions: status, interfaces, install_ca, uninstall_ca, start_pcap, start_mitm, stop, inspect.",
                success = false,
                toolTitle = toolTitle,
            )
        }
    }

    private fun handleStatus(
        toolTitle: String,
        prefs: com.openminis.app.capture.PacketCaptureSettings,
    ): ToolExecutionResult {
        val s = PacketCaptureManager.refreshStatus()
        val guestPcap = PacketCaptureManager.toGuestPath(s.pcapPath)
        val guestFlows = PacketCaptureManager.toGuestPath(s.flowsPath)
        val guestDir = PacketCaptureManager.toGuestPath(s.sessionDir)

        val out = buildString {
            appendLine("=== Packet Capture Status ===")
            appendLine("Root active: ${RootSandboxManager.isRootActive}")
            appendLine("Configured defaults: mode=${prefs.defaultMode}, iface=${prefs.defaultInterface}, mitmPorts=${prefs.defaultMitmPorts.joinToString(",")}, package=${prefs.defaultPackageFilter.ifBlank { "all" }}, maxPackets=${prefs.defaultMaxPackets}, autoInstallCa=${prefs.autoInstallCaOnMitm}")
            appendLine("PCAP running: ${s.pcapRunning} (packets captured: ${s.packetCount})")
            appendLine("MITM running: ${s.mitmRunning} (HTTP/TLS flows: ${s.flowCount})")
            if (s.activeMitmConfig != null) {
                appendLine("MITM proxy port: 127.0.0.1:${s.activeMitmConfig.proxyPort}, redirected ports: ${s.activeMitmConfig.ports}")
            }
            if (s.activePcapConfig != null) {
                appendLine("PCAP config: iface=${s.activePcapConfig.iface}, proto=${s.activePcapConfig.protocol}, port=${s.activePcapConfig.port}, host='${s.activePcapConfig.host}'")
            }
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

    private fun handleStartPcap(
        args: JSONObject,
        toolTitle: String,
        prefs: com.openminis.app.capture.PacketCaptureSettings,
    ): ToolExecutionResult {
        val config = PcapCaptureConfig(
            iface = args.optString("iface", "").trim().ifEmpty { prefs.defaultInterface },
            port = args.optInt("port", 0).coerceAtLeast(0),
            host = args.optString("host", "").trim(),
            protocol = args.optString("protocol", "all").ifBlank { "all" },
            bpfFilter = args.optString("bpf_filter", "").trim(),
            packageName = args.optString("package_name", "").trim().ifEmpty { prefs.defaultPackageFilter },
            maxPackets = if (args.has("max_packets")) {
                args.optInt("max_packets", prefs.defaultMaxPackets).coerceAtLeast(0)
            } else {
                prefs.defaultMaxPackets
            },
            durationSec = args.optInt("duration_sec", 0).coerceAtLeast(0),
        )
        val res = PacketCaptureManager.startPcap(config)
        return res.fold(
            onSuccess = { state ->
                val guestPcap = PacketCaptureManager.toGuestPath(state.pcapPath)
                val out = buildString {
                    appendLine("PCAP capture started.")
                    appendLine("Session: ${state.sessionId}")
                    appendLine("Interface: ${config.iface}, protocol: ${config.protocol}, port: ${config.port}, maxPackets: ${config.maxPackets}")
                    if (config.packageName.isNotBlank()) {
                        appendLine("Target app: ${config.packageName} (uid=${state.activePcapConfig?.targetUid})")
                    }
                    if (guestPcap != null) {
                        appendLine("PCAP output (sandbox path): $guestPcap")
                    }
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
        prefs: com.openminis.app.capture.PacketCaptureSettings,
    ): ToolExecutionResult {
        if (prefs.autoInstallCaOnMitm && !PacketCaptureManager.refreshStatus().caStatus.installedInSystem) {
            PacketCaptureManager.installSystemCa()
        }
        val ports = if (args.has("ports")) parsePortsList(args) else prefs.defaultMitmPorts
        val config = MitmCaptureConfig(
            ports = ports,
            packageName = args.optString("package_name", "").trim().ifEmpty { prefs.defaultPackageFilter },
        )
        val res = PacketCaptureManager.startMitm(config)
        return res.fold(
            onSuccess = { state ->
                val guestFlows = PacketCaptureManager.toGuestPath(state.flowsPath)
                val out = buildString {
                    appendLine("Transparent HTTP/HTTPS MITM capture started.")
                    appendLine("Session: ${state.sessionId}")
                    appendLine("Proxy listening on: 127.0.0.1:${state.activeMitmConfig?.proxyPort}")
                    appendLine("Redirected TCP ports: ${state.activeMitmConfig?.ports}")
                    if (config.packageName.isNotBlank()) {
                        appendLine("Target app: ${config.packageName} (uid=${state.activeMitmConfig?.targetUid})")
                    }
                    if (!state.caStatus.installedInSystem) {
                        appendLine("WARNING: OpenMinis Root CA is not installed in the system trust store yet. HTTPS clients may reject certificates until you run action='install_ca'.")
                    }
                    if (guestFlows != null) {
                        appendLine("Flows JSONL (sandbox path): $guestFlows")
                    }
                }.trimEnd()
                ToolExecutionResult(out, true, toolTitle = toolTitle)
            },
            onFailure = { e ->
                ToolExecutionResult("Failed to start MITM capture: ${e.message}", false, toolTitle = toolTitle)
            },
        )
    }

    private fun handleStop(args: JSONObject, toolTitle: String): ToolExecutionResult {
        val mode = args.optString("mode", "all").trim().lowercase()
        val state = when (mode) {
            "pcap" -> PacketCaptureManager.stopPcap()
            "mitm" -> PacketCaptureManager.stopMitm()
            else -> PacketCaptureManager.stopAll()
        }
        val guestPcap = PacketCaptureManager.toGuestPath(state.pcapPath)
        val guestFlows = PacketCaptureManager.toGuestPath(state.flowsPath)
        val out = buildString {
            appendLine("Capture stopped (mode=$mode).")
            appendLine("PCAP running: ${state.pcapRunning}, total packets: ${state.packetCount}")
            appendLine("MITM running: ${state.mitmRunning}, total flows: ${state.flowCount}")
            if (guestPcap != null) appendLine("PCAP file: $guestPcap")
            if (guestFlows != null) appendLine("Flows JSONL: $guestFlows")
        }.trimEnd()
        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    private fun handleInspect(args: JSONObject, toolTitle: String): ToolExecutionResult {
        val flowId = args.optLong("flow_id", -1L)
        val targetArg = args.optString("target", "").trim().lowercase()
        val target = when {
            flowId > 0L || targetArg == "flow_detail" -> "flow_detail"
            targetArg == "packets" -> "packets"
            targetArg == "flows" -> "flows"
            else -> {
                val st = PacketCaptureManager.state.value
                if (st.flowCount > 0L || st.mitmRunning) "flows" else "packets"
            }
        }

        if (target == "flow_detail") {
            if (flowId <= 0L) {
                return ToolExecutionResult("Error: 'flow_id' is required for target='flow_detail'.", false, toolTitle = toolTitle)
            }
            val flow = PacketCaptureManager.getFlowById(flowId)
                ?: return ToolExecutionResult("Flow #$flowId not found in ring buffer.", false, toolTitle = toolTitle)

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

        val limit = args.optInt("limit", 30).coerceIn(1, 100)
        val host = args.optString("host", "").ifBlank { null }
        val pkg = args.optString("package_name", "").ifBlank { null }

        if (target == "packets") {
            val proto = args.optString("protocol", "").ifBlank { null }
            val port = args.optInt("port", 0).takeIf { it > 0 }
            val packets = PacketCaptureManager.queryPackets(
                protocol = proto,
                host = host,
                port = port,
                packageName = pkg,
                limit = limit,
            )
            val guestPcap = PacketCaptureManager.toGuestPath(PacketCaptureManager.state.value.pcapPath)
            val out = buildString {
                appendLine("Captured packets (showing ${packets.size} of total ${PacketCaptureManager.state.value.packetCount}):")
                if (guestPcap != null) appendLine("PCAP file: $guestPcap")
                for (p in packets) {
                    val src = if (p.srcPort > 0) "${p.srcIp}:${p.srcPort}" else p.srcIp
                    val dst = if (p.dstPort > 0) "${p.dstIp}:${p.dstPort}" else p.dstIp
                    val flagsPart = if (p.flags.isNotEmpty()) " [${p.flags}]" else ""
                    val pkgPart = if (p.packageName.isNotEmpty()) " app=${p.packageName}" else ""
                    val previewPart = if (p.preview.isNotEmpty()) " | ${p.preview.take(60)}" else ""
                    appendLine("#${p.seq} [${p.iface}/${p.direction}] ${p.protocol} $src -> $dst ${p.length}B$flagsPart$pkgPart$previewPart")
                }
            }.trimEnd()
            return ToolExecutionResult(out, true, toolTitle = toolTitle)
        }

        val method = args.optString("method", "").ifBlank { null }
        val statusCode = args.optInt("status_code", 0).takeIf { it > 0 }
        val query = args.optString("query", "").ifBlank { null }
        val flows = PacketCaptureManager.queryFlows(
            host = host,
            method = method,
            status = statusCode,
            packageName = pkg,
            query = query,
            limit = limit,
        )
        val guestFlows = PacketCaptureManager.toGuestPath(PacketCaptureManager.state.value.flowsPath)
        val out = buildString {
            appendLine("Captured HTTP/TLS flows (showing ${flows.size} of total ${PacketCaptureManager.state.value.flowCount}):")
            if (guestFlows != null) appendLine("Flows JSONL: $guestFlows")
            for (f in flows) {
                val appPart = if (f.packageName.isNotEmpty()) " [${f.packageName}]" else ""
                val errPart = if (!f.error.isNullOrBlank()) " ERR=${f.error.take(60)}" else ""
                appendLine("#${f.id} ${f.method} ${f.statusCode} ${f.durationMs}ms (${f.responseBytes}B)$appPart ${f.url}$errPart")
            }
            if (flows.isNotEmpty()) {
                appendLine("Tip: pass action='inspect', target='flow_detail', flow_id=<id> to view full headers, bodies, and curl.")
            }
        }.trimEnd()
        return ToolExecutionResult(out, true, toolTitle = toolTitle)
    }

    private fun parsePortsList(args: JSONObject): List<Int> {
        val arr: JSONArray? = args.optJSONArray("ports")
        if (arr != null && arr.length() > 0) {
            val out = mutableListOf<Int>()
            for (i in 0 until arr.length()) {
                val p = arr.optInt(i, -1)
                if (p in 1..65535) out += p
            }
            if (out.isNotEmpty()) return out.distinct()
        }
        val singlePort = args.optInt("port", 0)
        if (singlePort in 1..65535) return listOf(singlePort)
        return listOf(80, 443)
    }
}
