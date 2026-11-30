package com.openminis.app.capture

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistent user settings & defaults for OpenMinis real packet capture.
 *
 * Because packet capture in OpenMinis is primarily driven by the AI Agent via
 * the `packet_capture` tool, this settings store lets users configure tool
 * availability, default network interface, default MITM ports, target App
 * filter, CA auto-install policy, and iptables cleanup behavior in Settings.
 */
data class PacketCaptureSettings(
    val toolEnabled: Boolean = true,
    val defaultMode: CaptureMode = CaptureMode.BOTH,
    val defaultInterface: String = "any",
    val defaultMitmPorts: List<Int> = listOf(80, 443),
    val defaultPackageFilter: String = "",
    val defaultMaxPackets: Int = 5000,
    val autoInstallCaOnMitm: Boolean = false,
    val autoCleanupIptablesOnStop: Boolean = true,
)

object PacketCapturePrefs {
    private const val PREFS_NAME = "packet_capture_prefs"
    private const val KEY_TOOL_ENABLED = "tool_enabled"
    private const val KEY_DEFAULT_MODE = "default_mode"
    private const val KEY_DEFAULT_IFACE = "default_iface"
    private const val KEY_DEFAULT_MITM_PORTS = "default_mitm_ports"
    private const val KEY_DEFAULT_PACKAGE = "default_package"
    private const val KEY_DEFAULT_MAX_PACKETS = "default_max_packets"
    private const val KEY_AUTO_INSTALL_CA = "auto_install_ca_on_mitm"
    private const val KEY_AUTO_CLEANUP_IPTABLES = "auto_cleanup_iptables"

    @Volatile
    private var cachedToolEnabled: Boolean = true

    val isToolEnabledCached: Boolean
        get() = cachedToolEnabled

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): PacketCaptureSettings {
        val p = prefs(context)
        val modeRaw = p.getString(KEY_DEFAULT_MODE, CaptureMode.BOTH.name)
        val mode = runCatching { CaptureMode.valueOf(modeRaw ?: CaptureMode.BOTH.name) }
            .getOrDefault(CaptureMode.BOTH)
        val ports = parsePortsCsv(p.getString(KEY_DEFAULT_MITM_PORTS, "80,443").orEmpty())
            .ifEmpty { listOf(80, 443) }
        val enabled = p.getBoolean(KEY_TOOL_ENABLED, true)
        cachedToolEnabled = enabled
        return PacketCaptureSettings(
            toolEnabled = enabled,
            defaultMode = mode,
            defaultInterface = p.getString(KEY_DEFAULT_IFACE, "any")?.trim().orEmpty().ifEmpty { "any" },
            defaultMitmPorts = ports,
            defaultPackageFilter = p.getString(KEY_DEFAULT_PACKAGE, "")?.trim().orEmpty(),
            defaultMaxPackets = p.getInt(KEY_DEFAULT_MAX_PACKETS, 5000).coerceIn(100, 100_000),
            autoInstallCaOnMitm = p.getBoolean(KEY_AUTO_INSTALL_CA, false),
            autoCleanupIptablesOnStop = p.getBoolean(KEY_AUTO_CLEANUP_IPTABLES, true),
        )
    }

    fun isToolEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TOOL_ENABLED, true).also { cachedToolEnabled = it }

    fun save(context: Context, settings: PacketCaptureSettings) {
        cachedToolEnabled = settings.toolEnabled
        val portsCsv = settings.defaultMitmPorts
            .filter { it in 1..65535 }
            .distinct()
            .ifEmpty { listOf(80, 443) }
            .joinToString(",")
        prefs(context).edit()
            .putBoolean(KEY_TOOL_ENABLED, settings.toolEnabled)
            .putString(KEY_DEFAULT_MODE, settings.defaultMode.name)
            .putString(KEY_DEFAULT_IFACE, settings.defaultInterface.trim().ifEmpty { "any" })
            .putString(KEY_DEFAULT_MITM_PORTS, portsCsv)
            .putString(KEY_DEFAULT_PACKAGE, settings.defaultPackageFilter.trim())
            .putInt(KEY_DEFAULT_MAX_PACKETS, settings.defaultMaxPackets.coerceIn(100, 100_000))
            .putBoolean(KEY_AUTO_INSTALL_CA, settings.autoInstallCaOnMitm)
            .putBoolean(KEY_AUTO_CLEANUP_IPTABLES, settings.autoCleanupIptablesOnStop)
            .apply()
    }

    /** Pure JVM-testable CSV port list parser (e.g. `"80, 443, 8080"` -> `[80, 443, 8080]`). */
    fun parsePortsCsv(raw: String): List<Int> =
        raw.split(',', ' ', ';')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..65535 }
            .distinct()

    /** Build a concise bilingual AI chat prompt reflecting the user's saved defaults. */
    fun buildAiCaptureStarterPrompt(settings: PacketCaptureSettings, isZh: Boolean): String {
        val pkgNote = settings.defaultPackageFilter.takeIf { it.isNotBlank() }
        return if (isZh) {
            buildString {
                append("请使用 `packet_capture` 工具帮我进行真抓包分析。")
                append("默认模式：${settings.defaultMode.name}，默认网卡：${settings.defaultInterface}，")
                append("默认 MITM 端口：${settings.defaultMitmPorts.joinToString(",")}")
                if (pkgNote != null) append("，默认目标包名：$pkgNote")
                append("。请先调用 `status` 检查当前 Root 沙盒与系统 CA 证书状态，然后根据需要启动抓包并实时汇总关键请求/数据包。")
            }
        } else {
            buildString {
                append("Please use the `packet_capture` tool to capture and analyze device network traffic. ")
                append("Defaults: mode=${settings.defaultMode.name}, iface=${settings.defaultInterface}, ")
                append("MITM ports=${settings.defaultMitmPorts.joinToString(",")}")
                if (pkgNote != null) append(", target package=$pkgNote")
                append(". Start by calling `status` to verify Root Sandbox & System CA status, then run capture and summarize key flows/packets.")
            }
        }
    }
}
