package com.openminis.app.capture

import com.openminis.app.sandbox.root.RootSandboxManager

/**
 * Manages the dedicated `OPENMINIS_MITM` NAT chain in `iptables` (`nat` table,
 * `OUTPUT` chain) for transparent local HTTP/HTTPS interception without loops.
 */
object IptablesRedirector {

    const val CHAIN_NAME = "OPENMINIS_MITM"
    const val QUIC_CHAIN_NAME = "OPENMINIS_MITM_QUIC"

    internal fun buildInstallScript(
        proxyPort: Int,
        myUid: Int,
        ports: List<Int>,
        targetUid: Int,
    ): String {
        require(proxyPort in 1..65535) { "Invalid proxyPort: $proxyPort" }
        val validPorts = ports.filter { it in 1..65535 }.distinct()
        require(validPorts.isNotEmpty()) { "At least one valid target port is required" }

        val sb = StringBuilder()
        sb.appendLine("set -e")
        sb.appendLine("export PATH=\"/system/bin:/vendor/bin:/sbin:/system/xbin:\$PATH\"")
        sb.appendLine("IPT=\"iptables\"")
        sb.appendLine("if iptables -w -t nat -L >/dev/null 2>&1; then IPT=\"iptables -w\"; fi")
        sb.appendLine("# Always clean any previous chains first (idempotent)")
        sb.appendLine("while \$IPT -t nat -D OUTPUT -j $CHAIN_NAME 2>/dev/null; do :; done")
        sb.appendLine("\$IPT -t nat -F $CHAIN_NAME 2>/dev/null || true")
        sb.appendLine("\$IPT -t nat -X $CHAIN_NAME 2>/dev/null || true")
        sb.appendLine("while \$IPT -t filter -D OUTPUT -j $QUIC_CHAIN_NAME 2>/dev/null; do :; done")
        sb.appendLine("\$IPT -t filter -F $QUIC_CHAIN_NAME 2>/dev/null || true")
        sb.appendLine("\$IPT -t filter -X $QUIC_CHAIN_NAME 2>/dev/null || true")
        sb.appendLine()
        sb.appendLine("# Build fresh $CHAIN_NAME NAT chain")
        sb.appendLine("\$IPT -t nat -N $CHAIN_NAME")
        sb.appendLine("\$IPT -t nat -A $CHAIN_NAME -d 127.0.0.0/8 -j RETURN")
        if (myUid >= 0) {
            sb.appendLine("\$IPT -t nat -A $CHAIN_NAME -m owner --uid-owner $myUid -j RETURN")
        }
        val uidMatch = if (targetUid >= 0) "-m owner --uid-owner $targetUid " else ""
        for (port in validPorts) {
            sb.appendLine(
                "\$IPT -t nat -A $CHAIN_NAME -p tcp ${uidMatch}--dport $port -j REDIRECT --to-ports $proxyPort",
            )
        }
        sb.appendLine("\$IPT -t nat -I OUTPUT 1 -j $CHAIN_NAME")
        if (443 in validPorts) {
            sb.appendLine()
            sb.appendLine("# Best-effort UDP/443 QUIC fallback so HTTP/3 clients downgrade to TCP HTTPS for MITM")
            sb.appendLine("if \$IPT -t filter -N $QUIC_CHAIN_NAME 2>/dev/null; then")
            sb.appendLine("  \$IPT -t filter -A $QUIC_CHAIN_NAME -d 127.0.0.0/8 -j RETURN 2>/dev/null || true")
            if (myUid >= 0) {
                sb.appendLine("  \$IPT -t filter -A $QUIC_CHAIN_NAME -m owner --uid-owner $myUid -j RETURN 2>/dev/null || true")
            }
            sb.appendLine("  \$IPT -t filter -A $QUIC_CHAIN_NAME -p udp ${uidMatch}--dport 443 -j REJECT --reject-with icmp-port-unreachable 2>/dev/null || \$IPT -t filter -A $QUIC_CHAIN_NAME -p udp ${uidMatch}--dport 443 -j DROP 2>/dev/null || true")
            sb.appendLine("  \$IPT -t filter -I OUTPUT 1 -j $QUIC_CHAIN_NAME 2>/dev/null || true")
            sb.appendLine("fi")
        }
        return sb.toString()
    }

    internal fun buildCleanupScript(): String = buildString {
        appendLine("export PATH=\"/system/bin:/vendor/bin:/sbin:/system/xbin:\$PATH\"")
        appendLine("IPT=\"iptables\"")
        appendLine("if iptables -w -t nat -L >/dev/null 2>&1; then IPT=\"iptables -w\"; fi")
        appendLine("while \$IPT -t nat -D OUTPUT -j $CHAIN_NAME 2>/dev/null; do :; done")
        appendLine("\$IPT -t nat -F $CHAIN_NAME 2>/dev/null || true")
        appendLine("\$IPT -t nat -X $CHAIN_NAME 2>/dev/null || true")
        appendLine("while \$IPT -t filter -D OUTPUT -j $QUIC_CHAIN_NAME 2>/dev/null; do :; done")
        appendLine("\$IPT -t filter -F $QUIC_CHAIN_NAME 2>/dev/null || true")
        appendLine("\$IPT -t filter -X $QUIC_CHAIN_NAME 2>/dev/null || true")
        appendLine("exit 0")
    }

    fun apply(
        proxyPort: Int,
        myUid: Int,
        ports: List<Int>,
        targetUid: Int = -1,
    ): Result<Unit> {
        if (!RootSandboxManager.isRootActive) {
            return Result.failure(IllegalStateException("Root access is required for iptables MITM redirection"))
        }
        val script = try {
            buildInstallScript(proxyPort, myUid, ports, targetUid)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        val result = RootSandboxManager.execRoot(
            shellScript = script,
            timeoutMs = 10_000L,
            globalMountNamespace = true,
        )
        return if (result.ok) {
            Result.success(Unit)
        } else {
            Result.failure(
                IllegalStateException(
                    "iptables redirect failed (exit ${result.exitCode}): ${result.combinedOutput.take(400)}",
                ),
            )
        }
    }

    fun cleanup(): Result<Unit> {
        if (!RootSandboxManager.isRootActive) {
            return Result.success(Unit)
        }
        val result = RootSandboxManager.execRoot(
            shellScript = buildCleanupScript(),
            timeoutMs = 10_000L,
            globalMountNamespace = true,
        )
        return if (result.ok) {
            Result.success(Unit)
        } else {
            Result.failure(
                IllegalStateException(
                    "iptables cleanup failed (exit ${result.exitCode}): ${result.combinedOutput.take(400)}",
                ),
            )
        }
    }
}
