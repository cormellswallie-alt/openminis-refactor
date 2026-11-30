package com.openminis.app.capture

import android.content.Context
import com.openminis.app.sandbox.root.RootSandboxManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages the L3/L4 raw packet capture subprocess (`libminis_pcap.so` via root,
 * with automatic `tcpdump` fallback when a custom BPF filter is supplied or the
 * bundled binary is absent).
 */
class PcapCaptureRunner(
    private val context: Context,
    private val onPacket: (CapturedPacket) -> Unit,
    private val onStopped: (error: String?) -> Unit = {},
) {

    private val running = AtomicBoolean(false)
    private val seqCounter = AtomicLong(0L)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var pidFile: File? = null

    @Volatile
    private var readerThread: Thread? = null

    val isRunning: Boolean
        get() = running.get()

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
        val useBundled = config.bpfFilter.isBlank() && bundledBin.exists() && bundledBin.canExecute()

        val pidMarker = File(pcapOutputFile.parentFile, ".pcap.pid")
        runCatching { pidMarker.delete() }
        pidFile = pidMarker

        val shellCmd = if (useBundled) {
            buildMinisPcapCommand(bundledBin.absolutePath, config, pcapOutputFile.absolutePath, pidMarker.absolutePath)
        } else {
            buildTcpdumpCommand(config, pcapOutputFile.absolutePath, pidMarker.absolutePath)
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
            running.set(true)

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

                            val enriched = enrichWithUid(parsed)
                            if (config.targetUid >= 0 && enriched.uid != config.targetUid) {
                                continue
                            }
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
                    runCatching { onStopped(exitErr) }
                }
            }, "openminis-pcap-stdout").apply { isDaemon = true }

            readerThread = outThread
            outThread.start()
            Result.success(Unit)
        } catch (e: Throwable) {
            running.set(false)
            process = null
            Result.failure(e)
        }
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
            // Give libminis_pcap.so a moment to flush pcap headers/records on SIGTERM.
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
        return "echo \$\$ > ${shellQuote(pidFilePath)}; exec ${args.joinToString(" ")}"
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

    companion object {

        private val TCPDUMP_IP_REGEX = Regex(
            """^(\d+(?:\.\d+)?)\s+(?:(\S+)\s+(In|Out|B|M|P)\s+)?(IP6?|ARP)\s+(.+)$""",
        )
        private val ENDPOINT_PAIR_REGEX = Regex("""^(\S+)\s+>\s+([^:]+):\s*(.*)$""")
        private val FLAGS_REGEX = Regex("""Flags\s+\[([^\]]+)]""")
        private val LENGTH_REGEX = Regex("""length\s+(\d+)""")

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
