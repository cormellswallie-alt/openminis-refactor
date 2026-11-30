package com.openminis.app.capture

import org.json.JSONObject

enum class CaptureMode {
    PCAP,
    MITM,
    BOTH,
}

data class NetworkInterfaceInfo(
    val name: String,
    val addresses: List<String>,
    val isUp: Boolean,
)

data class CapturedPacket(
    val seq: Long,
    val timestampMs: Long,
    val iface: String,
    val direction: String,
    val protocol: String,
    val srcIp: String,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val length: Int,
    val flags: String = "",
    val preview: String = "",
    val uid: Int = -1,
    val packageName: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("seq", seq)
        put("timestampMs", timestampMs)
        put("iface", iface)
        put("direction", direction)
        put("protocol", protocol)
        put("srcIp", srcIp)
        put("srcPort", srcPort)
        put("dstIp", dstIp)
        put("dstPort", dstPort)
        put("length", length)
        put("flags", flags)
        put("preview", preview)
        put("uid", uid)
        put("packageName", packageName)
    }
}

data class CapturedHttpFlow(
    val id: Long,
    val timestampMs: Long,
    val scheme: String,
    val method: String,
    val host: String,
    val port: Int,
    val path: String,
    val url: String,
    val statusCode: Int,
    val statusReason: String,
    val durationMs: Long,
    val requestHeaders: Map<String, String>,
    val requestBodyPreview: String,
    val responseHeaders: Map<String, String>,
    val responseBodyPreview: String,
    val requestBytes: Int,
    val responseBytes: Int,
    val uid: Int = -1,
    val packageName: String = "",
    val contentType: String = "",
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("scheme", scheme)
        put("method", method)
        put("host", host)
        put("port", port)
        put("path", path)
        put("url", url)
        put("statusCode", statusCode)
        put("statusReason", statusReason)
        put("durationMs", durationMs)
        put("requestHeaders", JSONObject().apply {
            requestHeaders.forEach { (k, v) -> put(k, v) }
        })
        put("requestBodyPreview", requestBodyPreview)
        put("responseHeaders", JSONObject().apply {
            responseHeaders.forEach { (k, v) -> put(k, v) }
        })
        put("responseBodyPreview", responseBodyPreview)
        put("requestBytes", requestBytes)
        put("responseBytes", responseBytes)
        put("uid", uid)
        put("packageName", packageName)
        put("contentType", contentType)
        if (error != null) put("error", error)
    }
}

data class CaInstallStatus(
    val caGenerated: Boolean = false,
    val installedInSystem: Boolean = false,
    val certHash: String = "",
    val certPath: String = "",
    val installMethod: String = "",
    val detail: String = "",
)

data class PcapCaptureConfig(
    val iface: String = "any",
    val port: Int = 0,
    val host: String = "",
    val protocol: String = "all",
    val bpfFilter: String = "",
    val packageName: String = "",
    val targetUid: Int = -1,
    val maxPackets: Int = 5000,
    val durationSec: Int = 0,
)

data class MitmCaptureConfig(
    val ports: List<Int> = listOf(80, 443),
    val packageName: String = "",
    val targetUid: Int = -1,
    val proxyPort: Int = 0,
)

data class PacketCaptureState(
    val pcapRunning: Boolean = false,
    val mitmRunning: Boolean = false,
    val sessionId: String? = null,
    val sessionDir: String? = null,
    val pcapPath: String? = null,
    val flowsPath: String? = null,
    val packetCount: Long = 0,
    val flowCount: Long = 0,
    val packets: List<CapturedPacket> = emptyList(),
    val flows: List<CapturedHttpFlow> = emptyList(),
    val caStatus: CaInstallStatus = CaInstallStatus(),
    val interfaces: List<NetworkInterfaceInfo> = emptyList(),
    val activePcapConfig: PcapCaptureConfig? = null,
    val activeMitmConfig: MitmCaptureConfig? = null,
    val lastError: String? = null,
)
