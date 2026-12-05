package com.openminis.app.ui.capture

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.capture.CaInstallStatus
import com.openminis.app.capture.CaptureMode
import com.openminis.app.capture.PacketCaptureManager
import com.openminis.app.capture.PacketCapturePrefs
import com.openminis.app.capture.PacketCaptureSettings
import com.openminis.app.capture.PacketCaptureState
import com.openminis.app.sandbox.root.RootSandboxManager
import com.openminis.app.sandbox.root.RootSandboxSnapshot
import com.openminis.app.sandbox.root.SandboxRuntimeStatus
import com.openminis.app.ui.components.ExpressiveArticulatedSeam
import com.openminis.app.ui.settings.ExpressiveTopBarActionButton
import com.openminis.app.ui.settings.SettingsCardBlock
import com.openminis.app.ui.settings.SettingsRow
import com.openminis.app.ui.settings.SettingsScaffold
import com.openminis.app.ui.settings.SettingsSection
import com.openminis.app.ui.settings.SettingsSwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val MAX_PACKET_OPTIONS = listOf(1000, 5000, 20000)
private const val SANDBOX_CAPTURES_PATH = "/var/minis/shared/captures/"

@Composable
private fun isZhLocale(): Boolean {
    val locales = LocalConfiguration.current.locales
    val lang = if (!locales.isEmpty) locales.get(0)?.language else null
    return lang.equals("zh", ignoreCase = true)
}

/**
 * Packet Capture Settings & AI Tool Configuration Screen.
 *
 * In OpenMinis, real packet capture is driven primarily by the AI Agent via the
 * `packet_capture` tool. This screen configures tool policy, Root/live capture status,
 * System Root CA trust for transparent HTTPS MITM, default capture parameters inherited
 * by the AI tool, and artifact storage management.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PacketCaptureScreen(
    onBack: () -> Unit,
    onLaunchAiCaptureChat: (prompt: String, sessionTitle: String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isZh = isZhLocale()

    val rootSnapshot by RootSandboxManager.snapshot.collectAsStateWithLifecycle()
    val captureState by PacketCaptureManager.state.collectAsStateWithLifecycle()
    val rootActive = rootSnapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT
    val anyCaptureRunning = captureState.pcapRunning || captureState.mitmRunning

    var settings by remember { mutableStateOf(PacketCapturePrefs.load(context)) }
    var ifaceInput by remember { mutableStateOf(settings.defaultInterface) }
    var portsInput by remember { mutableStateOf(settings.defaultMitmPorts.joinToString(",")) }
    var packageInput by remember { mutableStateOf(settings.defaultPackageFilter) }

    var busyRefresh by remember { mutableStateOf(false) }
    var busyCa by remember { mutableStateOf(false) }
    var busyStop by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }

    fun showFeedback(msg: String) {
        feedbackMessage = msg
    }

    fun persistSettings(updated: PacketCaptureSettings, message: String? = null) {
        settings = updated
        PacketCapturePrefs.save(context, updated)
        if (message != null) {
            showFeedback(message)
        }
    }

    fun buildSettingsFromInputs(): PacketCaptureSettings {
        val parsedPorts = PacketCapturePrefs.parsePortsCsv(portsInput).ifEmpty { listOf(80, 443) }
        val normalizedIface = ifaceInput.trim().ifEmpty { "any" }
        val normalizedPackage = packageInput.trim()
        return settings.copy(
            defaultInterface = normalizedIface,
            defaultMitmPorts = parsedPorts,
            defaultPackageFilter = normalizedPackage,
        )
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            PacketCaptureManager.init(context)
            PacketCaptureManager.refreshStatus()
            PacketCaptureManager.listInterfaces()
        }
    }

    LaunchedEffect(feedbackMessage) {
        if (feedbackMessage != null) {
            delay(2800L)
            feedbackMessage = null
        }
    }

    SettingsScaffold(
        title = if (isZh) "真抓包设置" else "Packet Capture Settings",
        onBack = onBack,
        actions = {
            ExpressiveTopBarActionButton(
                onClick = {
                    if (!busyRefresh) {
                        busyRefresh = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    RootSandboxManager.refresh(context)
                                    PacketCaptureManager.refreshStatus()
                                    PacketCaptureManager.listInterfaces()
                                }
                                showFeedback(if (isZh) "已刷新 Root 沙盒与网卡状态" else "Refreshed Root Sandbox & interfaces")
                            } finally {
                                busyRefresh = false
                            }
                        }
                    }
                },
                icon = Icons.Filled.Refresh,
                contentDescription = if (isZh) "刷新状态" else "Refresh status",
                enabled = !busyRefresh,
            )
        },
    ) {
        // Subtle transient feedback banner
        AnimatedVisibility(visible = feedbackMessage != null) {
            val msg = feedbackMessage.orEmpty()
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // =====================================================================
        // Section 1: Agent 工具调用与实时状态 (AI Tool Policy & Live Status)
        // =====================================================================
        SettingsSection(
            header = if (isZh) "Agent 工具调用与实时状态" else "AI Tool Policy & Live Status",
            footer = if (isZh) {
                "开启后，AI Agent 可在对话中自主调用 packet_capture 工具完成 L3/L4 原始抓包、HTTPS 透明 MITM 解密与流量汇总分析。"
            } else {
                "When enabled, the AI Agent can invoke the `packet_capture` tool during chat for raw L3/L4 PCAP, transparent HTTPS MITM, and live traffic analysis."
            },
        ) {
            SettingsSwitchRow(
                title = if (isZh) "允许 AI 调用 packet_capture 工具" else "Enable AI packet_capture Tool",
                subtitle = if (isZh) {
                    if (settings.toolEnabled) "已启用：AI 可根据下方默认参数启动真抓包" else "已禁用：AI 无法调用真抓包工具"
                } else {
                    if (settings.toolEnabled) "Enabled: AI can start captures using defaults below" else "Disabled: AI tool invocation is blocked"
                },
                checked = settings.toolEnabled,
                onCheckedChange = { enabled ->
                    persistSettings(
                        updated = settings.copy(toolEnabled = enabled),
                        message = if (isZh) {
                            if (enabled) "已允许 AI 调用 packet_capture 工具" else "已禁止 AI 调用 packet_capture 工具"
                        } else {
                            if (enabled) "AI packet_capture tool enabled" else "AI packet_capture tool disabled"
                        },
                    )
                },
                icon = Icons.Filled.AutoAwesome,
                iconColor = MaterialTheme.colorScheme.primary,
                showDivider = true,
            )

            LiveRuntimeStatusBlock(
                isZh = isZh,
                rootSnapshot = rootSnapshot,
                rootActive = rootActive,
                captureState = captureState,
                anyCaptureRunning = anyCaptureRunning,
                busyStop = busyStop,
                toolEnabled = settings.toolEnabled,
                onStopAndClean = {
                    if (!busyStop) {
                        busyStop = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    PacketCaptureManager.stopAll()
                                    PacketCaptureManager.refreshStatus()
                                }
                                showFeedback(
                                    if (isZh) "已停止所有抓包并清理 iptables 规则" else "Stopped capture & cleaned iptables rules",
                                )
                            } finally {
                                busyStop = false
                            }
                        }
                    }
                },
                onLaunchAiChat = {
                    val committed = buildSettingsFromInputs()
                    ifaceInput = committed.defaultInterface
                    portsInput = committed.defaultMitmPorts.joinToString(",")
                    packageInput = committed.defaultPackageFilter
                    persistSettings(committed)
                    val prompt = PacketCapturePrefs.buildAiCaptureStarterPrompt(committed, isZh)
                    val title = if (isZh) "AI 真抓包分析" else "AI Packet Capture"
                    onLaunchAiCaptureChat(prompt, title)
                },
            )
        }

        // =====================================================================
        // Section 2: HTTPS 系统根证书管理 (System Root CA for MITM)
        // =====================================================================
        SettingsSection(
            header = if (isZh) "HTTPS 系统根证书管理" else "System Root CA for MITM",
            footer = if (isZh) {
                "透明 MITM 解密 HTTPS 流量需要将自签名根证书写入系统信任库。Android 8–13 使用 /system/etc/security/cacerts，Android 14+ 使用 Conscrypt APEX 信任目录。"
            } else {
                "Decrypting HTTPS via transparent MITM requires installing the root CA into the system trust store: /system/etc/security/cacerts on Android 8–13, or the Conscrypt APEX store on Android 14+."
            },
        ) {
            SystemCaManagementBlock(
                isZh = isZh,
                caStatus = captureState.caStatus,
                rootActive = rootActive,
                busy = busyCa,
                onInstall = {
                    if (!busyCa) {
                        busyCa = true
                        scope.launch {
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    PacketCaptureManager.installSystemCa()
                                }
                                showFeedback(
                                    if (res.installedInSystem) {
                                        if (isZh) "系统 CA 证书安装成功" else "System CA installed"
                                    } else {
                                        res.detail.ifBlank {
                                            if (isZh) "系统 CA 安装失败" else "System CA install failed"
                                        }
                                    },
                                )
                            } finally {
                                busyCa = false
                            }
                        }
                    }
                },
                onUninstall = {
                    if (!busyCa) {
                        busyCa = true
                        scope.launch {
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    PacketCaptureManager.uninstallSystemCa()
                                }
                                showFeedback(
                                    if (!res.installedInSystem) {
                                        if (isZh) "已卸载系统 CA 证书" else "System CA uninstalled"
                                    } else {
                                        res.detail.ifBlank {
                                            if (isZh) "卸载系统 CA 失败" else "System CA uninstall failed"
                                        }
                                    },
                                )
                            } finally {
                                busyCa = false
                            }
                        }
                    }
                },
            )

            ExpressiveArticulatedSeam()

            SettingsSwitchRow(
                title = if (isZh) "AI 启动 MITM 时自动安装系统 CA" else "Auto-install CA on AI MITM start",
                subtitle = if (isZh) {
                    "若系统尚未信任 MITM 根证书，AI 启动 HTTPS 解密前自动执行安装"
                } else {
                    "Automatically install the System Root CA before AI starts MITM if not yet trusted"
                },
                checked = settings.autoInstallCaOnMitm,
                onCheckedChange = { checked ->
                    persistSettings(
                        updated = settings.copy(autoInstallCaOnMitm = checked),
                        message = if (isZh) "已更新自动安装 CA 策略" else "Updated CA auto-install policy",
                    )
                },
                icon = Icons.Filled.VerifiedUser,
                iconColor = MaterialTheme.colorScheme.tertiary,
                showDivider = false,
            )
        }

        // =====================================================================
        // Section 3: 默认抓包参数（AI 工具自动继承）
        // =====================================================================
        val parsedPortsPreview = remember(portsInput) { PacketCapturePrefs.parsePortsCsv(portsInput) }
        val interfaceChips = remember(captureState.interfaces) {
            buildList {
                add("any")
                captureState.interfaces.forEach { info ->
                    if (info.name.isNotBlank() && info.name !in this) {
                        add(info.name)
                    }
                }
            }
        }

        SettingsSection(
            header = if (isZh) "默认抓包参数（AI 工具自动继承）" else "Default Capture Parameters for AI Tool",
            footer = if (isZh) {
                "当 AI 调用 packet_capture 未显式指定参数时，将自动继承此处的默认模式、网卡、端口与过滤规则。"
            } else {
                "When the AI calls `packet_capture` without explicit arguments, these default mode, interface, ports, and filters are inherited automatically."
            },
        ) {
            SettingsCardBlock {
                // Default Capture Mode
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (isZh) "默认抓包模式" else "Default Capture Mode",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(CaptureMode.MITM, CaptureMode.PCAP, CaptureMode.BOTH).forEach { mode ->
                        val label = when (mode) {
                            CaptureMode.MITM -> "MITM"
                            CaptureMode.PCAP -> "PCAP"
                            CaptureMode.BOTH -> "BOTH"
                        }
                        FilterChip(
                            selected = settings.defaultMode == mode,
                            onClick = {
                                persistSettings(
                                    updated = settings.copy(defaultMode = mode),
                                    message = if (isZh) "默认模式已设为 $label" else "Default mode set to $label",
                                )
                            },
                            label = { Text(label) },
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Default Network Interface
                Text(
                    text = if (isZh) "默认抓取网卡 (PCAP)" else "Default Network Interface (PCAP)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    interfaceChips.forEach { ifaceName ->
                        FilterChip(
                            selected = ifaceInput.trim().equals(ifaceName, ignoreCase = false),
                            onClick = {
                                ifaceInput = ifaceName
                                persistSettings(
                                    updated = settings.copy(defaultInterface = ifaceName),
                                    message = if (isZh) "默认网卡已设为 $ifaceName" else "Default interface set to $ifaceName",
                                )
                            },
                            label = { Text(ifaceName, fontFamily = FontFamily.Monospace) },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = ifaceInput,
                    onValueChange = { next ->
                        ifaceInput = next
                        val trimmed = next.trim()
                        if (trimmed.isNotEmpty()) {
                            persistSettings(settings.copy(defaultInterface = trimmed))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(if (isZh) "自定义网卡名称" else "Custom interface name") },
                    placeholder = { Text("any / wlan0 / rmnet_data0 / tun0") },
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Default MITM Redirect TCP Ports
                OutlinedTextField(
                    value = portsInput,
                    onValueChange = { next ->
                        portsInput = next
                        val parsed = PacketCapturePrefs.parsePortsCsv(next)
                        if (parsed.isNotEmpty()) {
                            persistSettings(settings.copy(defaultMitmPorts = parsed))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    label = { Text(if (isZh) "默认 MITM 劫持 TCP 端口" else "Default MITM Redirect TCP Ports") },
                    placeholder = { Text("80,443,8080") },
                    supportingText = {
                        Text(
                            text = if (parsedPortsPreview.isEmpty()) {
                                if (isZh) "无效端口列表，保存时将回退为 80,443" else "No valid ports parsed; will fall back to 80,443"
                            } else {
                                if (isZh) {
                                    "已解析端口：${parsedPortsPreview.joinToString(", ")}"
                                } else {
                                    "Parsed ports: ${parsedPortsPreview.joinToString(", ")}"
                                }
                            },
                        )
                    },
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Default Target App Package Name
                OutlinedTextField(
                    value = packageInput,
                    onValueChange = { next ->
                        packageInput = next
                        persistSettings(settings.copy(defaultPackageFilter = next.trim()))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(if (isZh) "默认目标应用包名（可选）" else "Default Target App Package (Optional)") },
                    placeholder = { Text("com.example.app") },
                    supportingText = {
                        Text(
                            if (isZh) "留空则抓取全部应用流量" else "Leave blank to capture traffic from all apps",
                        )
                    },
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Default Max Packets
                Text(
                    text = if (isZh) "默认最大抓包数 (Max Packets)" else "Default Max Packets",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MAX_PACKET_OPTIONS.forEach { limit ->
                        FilterChip(
                            selected = settings.defaultMaxPackets == limit,
                            onClick = {
                                persistSettings(
                                    updated = settings.copy(defaultMaxPackets = limit),
                                    message = if (isZh) "默认最大抓包数已设为 $limit" else "Default max packets set to $limit",
                                )
                            },
                            label = { Text(limit.toString()) },
                        )
                    }
                }
            }

            ExpressiveArticulatedSeam()

            SettingsSwitchRow(
                title = if (isZh) "停止时自动清理 iptables 转发链" else "Auto-cleanup iptables on stop",
                subtitle = if (isZh) {
                    "结束 MITM 时立即移除 OPENMINIS_MITM 链，避免断网或流量异常"
                } else {
                    "Immediately remove the OPENMINIS_MITM chain on stop to keep device traffic clean"
                },
                checked = settings.autoCleanupIptablesOnStop,
                onCheckedChange = { checked ->
                    persistSettings(
                        updated = settings.copy(autoCleanupIptablesOnStop = checked),
                        message = if (isZh) "已更新 iptables 清理策略" else "Updated iptables cleanup policy",
                    )
                },
                icon = Icons.Filled.Security,
                iconColor = MaterialTheme.colorScheme.secondary,
                showDivider = true,
            )

            SettingsCardBlock {
                FilledTonalButton(
                    shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                    onClick = {
                        val committed = buildSettingsFromInputs()
                        ifaceInput = committed.defaultInterface
                        portsInput = committed.defaultMitmPorts.joinToString(",")
                        packageInput = committed.defaultPackageFilter
                        persistSettings(
                            updated = committed,
                            message = if (isZh) "默认抓包参数已保存" else "Default capture settings saved",
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Save,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (isZh) "保存默认参数" else "Save Default Parameters")
                }
            }
        }

        // =====================================================================
        // Section 4: 抓包产物与存储 (Capture Artifacts)
        // =====================================================================
        SettingsSection(
            header = if (isZh) "抓包产物与存储" else "Capture Artifacts",
            footer = if (isZh) {
                "PCAP 原始数据包（capture.pcap）与解密后的 HTTP/HTTPS 流（flows.jsonl）直接写入沙盒共享目录，AI 可用命令或脚本直接读取分析。"
            } else {
                "Raw PCAP files (capture.pcap) and decrypted HTTP/HTTPS flows (flows.jsonl) are written to the sandbox shared directory so the AI can read them directly."
            },
        ) {
            SettingsRow(
                title = if (isZh) "沙盒产物目录" else "Sandbox Artifacts Directory",
                subtitle = buildString {
                    append(SANDBOX_CAPTURES_PATH)
                    val sessionId = captureState.sessionId
                    if (!sessionId.isNullOrBlank()) {
                        append("\n")
                        append(if (isZh) "最近会话：" else "Latest session: ")
                        append(sessionId)
                    }
                },
                icon = Icons.Filled.FolderOpen,
                iconColor = MaterialTheme.colorScheme.primary,
                showChevron = false,
                showDivider = true,
            )

            SettingsRow(
                title = if (isZh) "清空内存缓存记录" else "Clear In-Memory Records",
                subtitle = if (isZh) {
                    "当前缓存：${captureState.packetCount} 个数据包 · ${captureState.flowCount} 条 MITM 流（不影响磁盘产物）"
                } else {
                    "Cached: ${captureState.packetCount} packets · ${captureState.flowCount} MITM flows (disk artifacts are kept)"
                },
                icon = Icons.Filled.DeleteOutline,
                iconColor = MaterialTheme.colorScheme.error,
                onClick = {
                    PacketCaptureManager.clearCaptured()
                    showFeedback(if (isZh) "已清空内存抓包缓存" else "Cleared in-memory capture records")
                },
                showChevron = false,
                showDivider = false,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun LiveRuntimeStatusBlock(
    isZh: Boolean,
    rootSnapshot: RootSandboxSnapshot,
    rootActive: Boolean,
    captureState: PacketCaptureState,
    anyCaptureRunning: Boolean,
    busyStop: Boolean,
    toolEnabled: Boolean,
    onStopAndClean: () -> Unit,
    onLaunchAiChat: () -> Unit,
) {
    SettingsCardBlock {
        // Root Sandbox Status Pill Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(
                        color = if (rootActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        shape = CircleShape,
                    ),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (rootActive) {
                        val provider = rootSnapshot.providerName.ifBlank { "Root" }
                        if (isZh) "Root 沙盒已就绪 (uid=0 · $provider)" else "Root Sandbox Active (uid=0 · $provider)"
                    } else {
                        if (isZh) "Root 沙盒不可用（当前为 PRoot 模式）" else "Root Sandbox Unavailable (PRoot mode)"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (rootActive) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                )
                val rootHint = if (rootActive) {
                    if (isZh) "支持底层原始 PCAP 抓包与 iptables 透明 MITM 转发" else "Supports raw PCAP capture & transparent iptables MITM"
                } else {
                    rootSnapshot.lastError?.takeIf { it.isNotBlank() }
                        ?: if (isZh) "真抓包需要 uid=0 Root 权限（su / Sui / 临时 Root）" else "Real packet capture requires uid=0 Root (su / Sui / temp-root)"
                }
                Text(
                    text = rootHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Live Capture State Summary Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = if (anyCaptureRunning) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (anyCaptureRunning) Icons.Outlined.Dns else Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = if (anyCaptureRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = when {
                            captureState.pcapRunning && captureState.mitmRunning ->
                                if (isZh) "AI 抓包运行中：PCAP + MITM" else "Active AI Capture: PCAP + MITM"
                            captureState.mitmRunning ->
                                if (isZh) "AI 抓包运行中：HTTPS MITM" else "Active AI Capture: HTTPS MITM"
                            captureState.pcapRunning ->
                                if (isZh) "AI 抓包运行中：原始 PCAP" else "Active AI Capture: Raw PCAP"
                            else ->
                                if (isZh) "当前空闲：无正在运行的抓包任务" else "Idle: No active capture session"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                val metricsLine = buildString {
                    append("PCAP: ${captureState.packetCount}")
                    append("  ·  ")
                    append("MITM: ${captureState.flowCount}")
                    val activePorts = captureState.activeMitmConfig?.ports.orEmpty()
                    if (captureState.mitmRunning && activePorts.isNotEmpty()) {
                        append("  ·  ")
                        append(if (isZh) "端口 " else "Ports ")
                        append(activePorts.joinToString(","))
                    }
                    val activeIface = captureState.activePcapConfig?.iface
                    if (captureState.pcapRunning && !activeIface.isNullOrBlank()) {
                        append("  ·  ")
                        append(activeIface)
                    }
                }
                Text(
                    text = metricsLine,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val err = captureState.lastError
                if (!err.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Emergency Stop & Clean iptables button when any capture is active
        if (anyCaptureRunning) {
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                onClick = onStopAndClean,
                enabled = !busyStop,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                if (busyStop) {
                    com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                        modifier = Modifier.size(16.dp),
                        color = MaterialTheme.colorScheme.onError,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.StopCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (isZh) "一键停止抓包并清理 iptables" else "Stop & Clean iptables")
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Prominent CTA button: Launch AI Capture in Chat
        Button(
            shapes = androidx.compose.material3.ButtonDefaults.shapes(),
            onClick = onLaunchAiChat,
            enabled = toolEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                imageVector = Icons.Filled.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(if (isZh) "在对话中让 AI 抓包" else "Launch AI Capture in Chat")
        }
    }
}

@Composable
private fun SystemCaManagementBlock(
    isZh: Boolean,
    caStatus: CaInstallStatus,
    rootActive: Boolean,
    busy: Boolean,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
) {
    SettingsCardBlock {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (caStatus.installedInSystem) Icons.Filled.VerifiedUser else Icons.Filled.Warning,
                contentDescription = null,
                tint = if (caStatus.installedInSystem) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (caStatus.installedInSystem) {
                        if (isZh) "系统根证书已安装并受信任" else "System Root CA Installed & Trusted"
                    } else {
                        if (isZh) "系统根证书尚未安装" else "System Root CA Not Installed"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                val meta = buildString {
                    if (caStatus.certHash.isNotBlank()) {
                        append("Hash: ${caStatus.certHash}")
                    }
                    if (caStatus.installMethod.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(caStatus.installMethod)
                    }
                }
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (caStatus.detail.isNotBlank()) {
                    Text(
                        text = caStatus.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = if (isZh) {
                "兼容路径：Android 8–13 (/system/etc/security/cacerts) · Android 14+ (Conscrypt APEX)"
            } else {
                "Targets: Android 8–13 (/system/etc/security/cacerts) · Android 14+ (Conscrypt APEX)"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilledTonalButton(
                shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                onClick = onInstall,
                enabled = rootActive && !busy,
                modifier = Modifier.weight(1f),
            ) {
                if (busy) {
                    com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(if (isZh) "安装系统 CA" else "Install System CA")
            }

            OutlinedButton(
                shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                onClick = onUninstall,
                enabled = rootActive && !busy && caStatus.installedInSystem,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (isZh) "卸载 CA" else "Uninstall CA")
            }
        }
    }
}
