package com.openminis.app.capture

import android.content.Context
import com.openminis.app.sandbox.root.RootSandboxManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages the L3/L4 raw packet capture subprocess (`libminis_pcap.so` via root,
 * with automatic `tcpdump` fallback when a complex BPF filter is supplied and
 * `tcpdump` is installed on the device).
 *
 * Key reliability guarantees:
 * - Translates common BPF expressions (`tcp port 443`, `host 1.2.3.4`, `udp and port 53`)
 *   to native `libminis_pcap.so` filters whenever `tcpdump` is not installed.
 * - Resolves domain hostnames (`host="api.github.com"`) to IP addresses + payload matching
 *   so `libminis_pcap.so` never silently drops 100% of traffic on non-IP host filters.
 * - Verifies subprocess health for 300ms after spawn so immediate errors fail synchronously
 *   with real stderr instead of falsely reporting "started".
 */
class PcapCaptureRunner(
    private val context: Context,
    private val onPacket: (CapturedPacket) -> Unit,
    private val onStopped: (error: String?) -> Unit = {},
) {

    private val running = AtomicBoolean(false)
    private val seqCounter = AtomicLong(0L)
    private val rawPacketCount = AtomicLong(0L)
    private val matchedPacketCount = AtomicLong(0L)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var pidFile: File? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var finishedLatch = CountDownLatch(0)

    @Volatile
    var activeBackend: String = "libminis_pcap.so"
        private set

    @Volatile
    var startupNote: String = ""
        private set

    val isRunning: Boolean
        get() = running.get()

    val rawObservedCount: Long
        get() = rawPacketCount.get()

    val matchedCount: Long
        get() = matchedPacketCount.get()

    fun start(config: PcapCaptureConfig, pcapOutputFile: File): Result<Unit> {
        if (running.get()) {
            return Result.failure(IllegalStateException("PCAP capture is already running"))
        }
        if (!RootSandboxManager.isRootActive) {
            return Result.failure(IllegalStateException("Root access is required for L3/L4 packet capture"))
        }

        pcapOutputFile.parentFile?.mkdirs()
        val nativeDir = context.applicationInfo?.nativeLibraryDir.orEmpty()
        val bundledBin = File(nativeDir, "libminis_pcap.so")
        val hasBundled = bundledBin.exists() && bundledBin.canExecute()

        var effectiveConfig = config
        val notes = mutableListOf<String>()

        // Decide backend cleanly: prefer bundled libminis_pcap.so unless complex BPF requires tcpdump.
        val useBundled: Boolean = if (config.bpfFilter.isBlank()) {
            hasBundled
        } else if (!hasBundled) {
            false
        } else if (hasTcpdumpOnDevice()) {
            false
        } else {
            val translated = translateSimpleBpfToFilters(config.bpfFilter)
            if (translated != null) {
                effectiveConfig = config.copy(
                    protocol = translated.protocol.ifBlank { config.protocol },
                    port = if (translated.port > 0) translated.port else config.port,
                    host = translated.host.ifBlank { config.host },
                    bpfFilter = "",
                )
                notes += "tcpdump not installed; translated bpf_filter '${config.bpfFilter}' to built-in libminis_pcap.so filters (proto=${effectiveConfig.protocol}, port=${effectiveConfig.port}, host='${effectiveConfig.host}')"
                true
            } else {
                return Result.failure(
                    IllegalStateException(
                        "tcpdump is not installed on this device, so complex bpf_filter '${config.bpfFilter}' cannot be executed. " +
                            "Omit bpf_filter and use iface/protocol/port/host with the built-in libminis_pcap.so capturer.",
                    ),
                )
            }
        }

        if (!useBundled && !hasTcpdumpOnDevice()) {
            return Result.failure(
                IllegalStateException(
                    "Neither bundled libminis_pcap.so nor system tcpdump is available on this device.",
                ),
            )
        }

        // If `host` is a domain name (not an IP literal), resolve IPs so libminis_pcap.so doesn't
        // silently drop all packets when comparing numeric srcIp/dstIp against a hostname string.
        val hostQuery = effectiveConfig.host.trim()
        var domainFilterHost: String? = null
        var resolvedDomainIps: Set<String> = emptySet()
        if (useBundled && hostQuery.isNotEmpty() && MitmCaManager.parseIpLiteral(hostQuery) == null) {
            domainFilterHost = hostQuery.lowercase(Locale.US)
            resolvedDomainIps = resolveDomainIps(hostQuery)
            // Clear native --host so minis_pcap emits candidates for Kotlin IP + SNI/HTTP-Host matching.
            effectiveConfig = effectiveConfig.copy(host = "")
            notes += if (resolvedDomainIps.isNotEmpty()) {
                "Resolved host '$hostQuery' -> ${resolvedDomainIps.joinToString(", ")}"
            } else {
                "Matching host '$hostQuery' against packet payload/DNS/SNI (DNS lookup returned no IPs)"
            }
        }

        activeBackend = if (useBundled) "libminis_pcap.so" else "tcpdump"
        startupNote = notes.joinToString("; ")

        val pidMarker = File(pcapOutputFile.parentFile, ".pcap.pid")
        runCatching { pidMarker.delete() }
        pidFile = pidMarker

        val shellCmd = if (useBundled) {
            buildMinisPcapCommand(bundledBin.absolutePath, effectiveConfig, pcapOutputFile.absolutePath, pidMarker.absolutePath)
        } else {
            buildTcpdumpCommand(effectiveConfig, pcapOutputFile.absolutePath, pidMarker.absolutePath)
        }

        val cmdList = RootSandboxManager.buildRootProcessCommand(
            shellScript = shellCmd,
            globalMountNamespace = true,
        ) ?: return Result.failure(IllegalStateException("Unable to construct root command for packet capture"))

        return try {
            val proc = ProcessBuilder(cmdList)
                .redirectErrorStream(false)
                .start()

            process = proc
            seqCounter.set(0L)
            rawPacketCount.set(0L)
            matchedPacketCount.set(0L)
            running.set(true)
            val latch = CountDownLatch(1)
            finishedLatch = latch

            val stderrBuf = StringBuilder()
            val errThread = Thread({
                runCatching {
                    BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (stderrBuf.length < 2048) {
                                stderrBuf.appendLine(line)
                            }
                        }
                    }
                }
            }, "openminis-pcap-stderr").apply { isDaemon = true }
            errThread.start()

            val outThread = Thread({
                var exitErr: String? = null
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            val raw = line?.trim().orEmpty()
                            if (raw.isEmpty()) continue
                            val parsed = if (useBundled) {
                                parsePcapJsonLine(raw)
                            } else {
                                parseTcpdumpLine(raw, seqCounter.incrementAndGet())
                            } ?: continue

                            rawPacketCount.incrementAndGet()

                            if (domainFilterHost != null && !matchesDomainFilter(parsed, domainFilterHost, resolvedDomainIps)) {
                                continue
                            }

                            val enriched = enrichWithUid(parsed)
                            if (effectiveConfig.targetUid >= 0 && enriched.uid != effectiveConfig.targetUid) {
                                continue
                            }
                            matchedPacketCount.incrementAndGet()
                            runCatching { onPacket(enriched) }
                        }
                    }
                    val exitCode = runCatching { proc.waitFor() }.getOrDefault(0)
                    runCatching { errThread.join(1000L) }
                    if (running.get() && exitCode != 0 && exitCode != 143 && exitCode != 130) {
                        val detail = stderrBuf.toString().trim()
                        exitErr = if (detail.isNotEmpty()) {
                            "Capture exited ($exitCode): ${detail.take(400)}"
                        } else {
                            "Capture process exited with code $exitCode"
                        }
                    }
                } catch (e: Throwable) {
                    if (running.get()) {
                        exitErr = "Capture read error: ${e.message}"
                    }
                } finally {
                    running.set(false)
                    process = null
                    runCatching { pidMarker.delete() }
                    latch.countDown()
                    runCatching { onStopped(exitErr) }
                }
            }, "openminis-pcap-stdout").apply { isDaemon = true }

            readerThread = outThread
            outThread.start()

            // Health-check subprocess startup for up to 300ms so bad iface/BPF/permission errors
            // fail synchronously with real stderr instead of silently dying after reporting success.
            val checkDeadline = System.currentTimeMillis() + 300L
            while (System.currentTimeMillis() < checkDeadline) {
                if (!proc.isAlive) {
                    val code = runCatching { proc.exitValue() }.getOrDefault(1)
                    if (code != 0) {
                        runCatching { errThread.join(500L) }
                        val detail = stderrBuf.toString().trim().ifEmpty { "process exited immediately with code $code" }
                        running.set(false)
                        process = null
                        return Result.failure(IllegalStateException("PCAP startup failed ($activeBackend, exit=$code): ${detail.take(400)}"))
                    }
                    break
                }
                if (rawPacketCount.get() > 0L) break
                runCatching { Thread.sleep(25L) }
            }

            Result.success(Unit)
        } catch (e: Throwable) {
            running.set(false)
            process = null
            Result.failure(e)
        }
    }

    /** Block until the capture process exits naturally (e.g. duration_sec/max_packets) or timeout elapses. */
    fun awaitFinish(timeoutMs: Long): Boolean {
        if (!running.get()) return true
        return runCatching {
            finishedLatch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    /**
     * Stops the capture process cleanly using `kill -TERM` so `libminis_pcap.so`
     * flushes and finalizes the `.pcap` file before exiting.
     */
    fun stop() {
        running.set(false)
        val marker = pidFile
        if (marker != null && marker.exists() && RootSandboxManager.isRootActive) {
            val pidText = runCatching { marker.readText().trim() }.getOrNull().orEmpty()
            val pid = pidText.toIntOrNull()
            if (pid != null && pid > 1) {
                runCatching {
                    RootSandboxManager.execRoot(
                        shellScript = "kill -TERM $pid 2>/dev/null || true",
                        timeoutMs = 3_000L,
                        globalMountNamespace = true,
                    )
                }
            }
        }

        val proc = process
        if (proc != null) {
            val deadline = System.currentTimeMillis() + 1500L
            while (proc.isAlive && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(50L) }
            }
            if (proc.isAlive) {
                runCatching { proc.destroy() }
                val killDeadline = System.currentTimeMillis() + 500L
                while (proc.isAlive && System.currentTimeMillis() < killDeadline) {
                    runCatching { Thread.sleep(50L) }
                }
            }
            if (proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }
        }
        process = null
        runCatching { marker?.delete() }
    }

    private fun hasTcpdumpOnDevice(): Boolean {
        val check = RootSandboxManager.execRoot(
            shellScript = "export PATH=\"/system/bin:/system/xbin:/vendor/bin:/sbin:\$PATH\"; command -v tcpdump >/dev/null 2>&1 || [ -x /system/bin/tcpdump ] || [ -x /system/xbin/tcpdump ] || [ -x /vendor/bin/tcpdump ]",
            timeoutMs = 3_000L,
            globalMountNamespace = true,
        )
        return check.ok
    }

    private fun resolveDomainIps(host: String): Set<String> = runCatching {
        InetAddress.getAllByName(host)
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .filter { it.isNotBlank() }
            .toSet()
    }.getOrDefault(emptySet())

    private fun matchesDomainFilter(
        packet: CapturedPacket,
        domainLower: String,
        resolvedIps: Set<String>,
    ): Boolean {
        if (resolvedIps.isNotEmpty() && (packet.srcIp in resolvedIps || packet.dstIp in resolvedIps)) {
            return true
        }
        return packet.preview.contains(domainLower, ignoreCase = true)
    }

    private fun enrichWithUid(packet: CapturedPacket): CapturedPacket {
        if (packet.protocol != "TCP" && packet.protocol != "UDP") return packet
        val preferredPort = when (packet.direction) {
            "out" -> packet.srcPort
            "in" -> packet.dstPort
            else -> if (packet.srcPort >= 1024) packet.srcPort else packet.dstPort
        }
        var uid = SocketUidResolver.resolveUidForLocalPort(preferredPort, packet.protocol)
        if (uid < 0) {
            val fallbackPort = if (preferredPort == packet.srcPort) packet.dstPort else packet.srcPort
            uid = SocketUidResolver.resolveUidForLocalPort(fallbackPort, packet.protocol)
        }
        if (uid < 0) return packet
        val pkg = SocketUidResolver.resolvePackageName(context, uid)
        return packet.copy(uid = uid, packageName = pkg)
    }

    private fun buildMinisPcapCommand(
        binPath: String,
        config: PcapCaptureConfig,
        pcapPath: String,
        pidFilePath: String,
    ): String {
        val args = mutableListOf(
            shellQuote(binPath),
            "--iface", shellQuote(config.iface.ifBlank { "any" }),
            "--pcap", shellQuote(pcapPath),
        )
        if (config.port > 0) {
            args += listOf("--port", config.port.toString())
        }
        if (config.host.isNotBlank()) {
            args += listOf("--host", shellQuote(config.host.trim()))
        }
        if (config.protocol.isNotBlank() && !config.protocol.equals("all", ignoreCase = true)) {
            args += listOf("--proto", shellQuote(config.protocol.trim()))
        }
        if (config.maxPackets > 0) {
            args += listOf("--max-packets", config.maxPackets.toString())
        }
        if (config.durationSec > 0) {
            args += listOf("--duration", config.durationSec.toString())
        }
        return "umask 022; echo \$\$ > ${shellQuote(pidFilePath)}; exec ${args.joinToString(" ")}"
    }

    private fun buildTcpdumpCommand(
        config: PcapCaptureConfig,
        pcapPath: String,
        pidFilePath: String,
    ): String {
        val filterParts = mutableListOf<String>()
        if (config.bpfFilter.isNotBlank()) {
            filterParts += "(${config.bpfFilter.trim()})"
        } else {
            if (config.protocol.isNotBlank() && !config.protocol.equals("all", ignoreCase = true)) {
                filterParts += config.protocol.trim().lowercase()
            }
            if (config.port > 0) {
                filterParts += "port ${config.port}"
            }
            if (config.host.isNotBlank()) {
                filterParts += "host ${config.host.trim()}"
            }
        }
        val filterExpr = filterParts.joinToString(" and ")
        val iface = config.iface.ifBlank { "any" }
        val countArg = if (config.maxPackets > 0) "-c ${config.maxPackets}" else ""
        val qPcap = shellQuote(pcapPath)
        val qIface = shellQuote(iface)
        val qPid = shellQuote(pidFilePath)
        val timeoutPrefix = if (config.durationSec > 0) {
            "if command -v timeout >/dev/null 2>&1; then TIMEOUT_PFX=\"timeout -s TERM ${config.durationSec}\"; else TIMEOUT_PFX=\"\"; fi"
        } else {
            "TIMEOUT_PFX=\"\""
        }

        return """
            umask 022
            export PATH="/system/bin:/system/xbin:/vendor/bin:/sbin:${'$'}PATH"
            TCPDUMP=""
            for CAND in tcpdump /system/bin/tcpdump /system/xbin/tcpdump /vendor/bin/tcpdump; do
              if command -v "${'$'}CAND" >/dev/null 2>&1; then TCPDUMP="${'$'}CAND"; break; fi
              if [ -x "${'$'}CAND" ]; then TCPDUMP="${'$'}CAND"; break; fi
            done
            if [ -z "${'$'}TCPDUMP" ]; then
              echo "tcpdump binary not found on device" >&2
              exit 127
            fi
            $timeoutPrefix
            echo "${'$'}${'$'}" > $qPid
            if "${'$'}TCPDUMP" --help 2>&1 | grep -q -- '--print'; then
              exec ${'$'}TIMEOUT_PFX "${'$'}TCPDUMP" -i $qIface -nn -l -tt -U -s 0 $countArg -w $qPcap --print ${if (filterExpr.isNotBlank()) shellQuote(filterExpr) else ""}
            else
              exec ${'$'}TIMEOUT_PFX "${'$'}TCPDUMP" -i $qIface -nn -l -tt -s 0 $countArg ${if (filterExpr.isNotBlank()) shellQuote(filterExpr) else ""}
            fi
        """.trimIndent()
    }

    internal data class SimpleBpfTranslation(
        val protocol: String = "",
        val port: Int = 0,
        val host: String = "",
    )

    companion object {

        private val TCPDUMP_IP_REGEX = Regex(
            """^(\d+(?:\.\d+)?)\s+(?:(\S+)\s+(In|Out|B|M|P)\s+)?(IP6?|ARP)\s+(.+)$""",
        )
        private val ENDPOINT_PAIR_REGEX = Regex("""^(\S+)\s+>\s+([^:]+):\s*(.*)$""")
        private val FLAGS_REGEX = Regex("""Flags\s+\[([^\]]+)]""")
        private val LENGTH_REGEX = Regex("""length\s+(\d+)""")

        /**
         * Translates simple AND-joined BPF filters (e.g. `"tcp port 443"`, `"udp and port 53"`,
         * `"host 1.2.3.4 and tcp port 80"`, `"icmp"`) into native `libminis_pcap.so` filters
         * so captures succeed even when `tcpdump` is absent on stock Android devices.
         * Returns `null` for complex expressions (`or`, `not`, `net`, `portrange`, etc.).
         */
        internal fun translateSimpleBpfToFilters(bpf: String): SimpleBpfTranslation? {
            val cleaned = bpf.trim().removeSurrounding("(", ")").trim()
            if (cleaned.isEmpty()) return SimpleBpfTranslation()
            val tokens = cleaned.split(Regex("\\s+")).map { it.lowercase(Locale.US) }
            var proto = ""
            var port = 0
            var host = ""
            var i = 0
            while (i < tokens.size) {
                when (val tok = tokens[i]) {
                    "and", "&&" -> i++
                    "src", "dst" -> {
                        if (i + 1 >= tokens.size) return null
                        val next = tokens[i + 1]
                        if (next != "port" && next != "host") return null
                        i++
                    }
                    "tcp", "udp", "icmp", "icmp6", "arp" -> {
                        val normalized = if (tok == "icmp6") "icmp" else tok
                        if (proto.isNotEmpty() && proto != normalized) return null
                        proto = normalized
                        i++
                    }
                    "port" -> {
                        if (i + 1 >= tokens.size) return null
                        val p = tokens[i + 1].toIntOrNull() ?: return null
                        if (p !in 1..65535) return null
                        if (port > 0 && port != p) return null
                        port = p
                        i += 2
                    }
                    "host" -> {
                        if (i + 1 >= tokens.size) return null
                        val h = tokens[i + 1]
                        if (h.isBlank() || h == "and" || h == "or" || h == "not") return null
                        if (host.isNotEmpty() && host != h) return null
                        host = h
                        i += 2
                    }
                    else -> return null
                }
            }
            return if (proto.isNotEmpty() || port > 0 || host.isNotEmpty()) {
                SimpleBpfTranslation(protocol = proto, port = port, host = host)
            } else {
                null
            }
        }

        /**
         * Parses one JSONL line emitted by `libminis_pcap.so` (`minis_pcap.c`).
         */
        internal fun parsePcapJsonLine(line: String): CapturedPacket? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val seq = obj.optLong("seq", -1L)
            if (seq < 0L) return null
            return CapturedPacket(
                seq = seq,
                timestampMs = obj.optLong("tsMs", System.currentTimeMillis()),
                iface = obj.optString("iface", "any"),
                direction = obj.optString("dir", "other"),
                protocol = obj.optString("proto", "OTHER"),
                srcIp = obj.optString("srcIp", ""),
                srcPort = obj.optInt("srcPort", 0),
                dstIp = obj.optString("dstIp", ""),
                dstPort = obj.optInt("dstPort", 0),
                length = obj.optInt("len", 0),
                flags = obj.optString("flags", ""),
                preview = obj.optString("preview", ""),
            )
        }

        /**
         * Parses one text line emitted by `tcpdump -nn -l -tt`.
         */
        internal fun parseTcpdumpLine(line: String, seq: Long): CapturedPacket? {
            val trimmed = line.trim()
            val match = TCPDUMP_IP_REGEX.matchEntire(trimmed) ?: return null

            val tsDouble = match.groupValues[1].toDoubleOrNull()
            val tsMs = if (tsDouble != null) (tsDouble * 1000.0).toLong() else System.currentTimeMillis()
            val iface = match.groupValues[2].ifEmpty { "any" }
            val dirRaw = match.groupValues[3]
            val direction = when (dirRaw) {
                "In" -> "in"
                "Out" -> "out"
                "B" -> "bcast"
                "M" -> "mcast"
                else -> "other"
            }
            val l3 = match.groupValues[4]
            val rest = match.groupValues[5]

            if (l3 == "ARP") {
                return CapturedPacket(
                    seq = seq,
                    timestampMs = tsMs,
                    iface = iface,
                    direction = direction,
                    protocol = "ARP",
                    srcIp = "",
                    srcPort = 0,
                    dstIp = "",
                    dstPort = 0,
                    length = LENGTH_REGEX.find(rest)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                    preview = rest.take(160),
                )
            }

            val epMatch = ENDPOINT_PAIR_REGEX.matchEntire(rest) ?: return null
            val (srcIp, srcPort) = splitTcpdumpEndpoint(epMatch.groupValues[1])
            val (dstIp, dstPort) = splitTcpdumpEndpoint(epMatch.groupValues[2])
            val detail = epMatch.groupValues[3]

            val flagsRaw = FLAGS_REGEX.find(detail)?.groupValues?.get(1).orEmpty()
            val protocol = when {
                flagsRaw.isNotEmpty() || detail.contains("tcp ", ignoreCase = true) -> "TCP"
                detail.startsWith("UDP", ignoreCase = true) || detail.contains(" UDP,", ignoreCase = true) -> "UDP"
                detail.contains("ICMP6", ignoreCase = true) -> "ICMPV6"
                detail.contains("ICMP", ignoreCase = true) -> "ICMP"
                srcPort > 0 || dstPort > 0 -> "UDP"
                else -> "OTHER"
            }
            val length = LENGTH_REGEX.find(detail)?.groupValues?.get(1)?.toIntOrNull() ?: 0

            return CapturedPacket(
                seq = seq,
                timestampMs = tsMs,
                iface = iface,
                direction = direction,
                protocol = protocol,
                srcIp = srcIp,
                srcPort = srcPort,
                dstIp = dstIp,
                dstPort = dstPort,
                length = length,
                flags = translateTcpdumpFlags(flagsRaw),
                preview = detail.take(160),
            )
        }

        private fun splitTcpdumpEndpoint(endpoint: String): Pair<String, Int> {
            val clean = endpoint.trim()
            val lastDot = clean.lastIndexOf('.')
            if (lastDot <= 0 || lastDot == clean.length - 1) {
                return clean to 0
            }
            val maybePort = clean.substring(lastDot + 1).toIntOrNull()
            return if (maybePort != null && maybePort in 1..65535) {
                clean.substring(0, lastDot) to maybePort
            } else {
                clean to 0
            }
        }

        private fun translateTcpdumpFlags(raw: String): String {
            if (raw.isEmpty()) return ""
            val out = mutableListOf<String>()
            for (ch in raw) {
                when (ch) {
                    'S' -> out += "SYN"
                    '.' -> out += "ACK"
                    'F' -> out += "FIN"
                    'R' -> out += "RST"
                    'P' -> out += "PSH"
                    'U' -> out += "URG"
                }
            }
            return out.joinToString(",")
        }

        private fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }
}
