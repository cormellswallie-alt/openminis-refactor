package com.openminis.app.ui.sandbox

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.sandbox.root.BridgeKind
import com.openminis.app.sandbox.root.CompatibilityMatchLevel
import com.openminis.app.sandbox.root.DeviceKernelReport
import com.openminis.app.sandbox.root.ProjectCategory
import com.openminis.app.sandbox.root.RootEcosystemProject
import com.openminis.app.sandbox.root.RootSandboxManager
import com.openminis.app.sandbox.root.SandboxRuntimeStatus
import com.openminis.app.sandbox.root.TempRootBridge
import com.openminis.app.sandbox.root.TempRootDiagnostics
import com.openminis.app.ui.settings.SettingsScaffold
import com.openminis.app.ui.settings.SettingsSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SU_QUICK_PATHS = listOf(
    "/data/local/tmp/su",
    "/data/adb/ksu/bin/ksud",
    "/sbin/su",
)

private val SOCKET_QUICK_ADDRESSES = listOf(
    "/data/local/tmp/rootd.sock",
    "openminis_rootd",
)

@Composable
private fun isZhLocale(): Boolean {
    val locales = LocalConfiguration.current.locales
    val lang = if (!locales.isEmpty) locales.get(0)?.language else null
    return lang.equals("zh", ignoreCase = true)
}

/**
 * Device Kernel & Compatibility Diagnostics + External Temporary Root Bridge screen.
 *
 * Sections:
 * 1. Device Kernel & Compatibility Diagnostics (uname -r, GKI/KMI, Bootloader, SELinux, Sandbox).
 * 2. Matched Open-Source Projects & One-Tap AI Assistant Collaboration.
 * 3. External Temporary Root Bridge Hot-Takeover (Custom `su`/`ksud` path or Local Unix Socket).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TempRootScreen(
    onBack: () -> Unit,
    onLaunchAiChat: (prompt: String, sessionTitle: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zh = isZhLocale()

    val rootSnapshot by RootSandboxManager.snapshot.collectAsStateWithLifecycle()
    val bridgeConfig by TempRootBridge.activeConfig.collectAsStateWithLifecycle()

    var report by remember { mutableStateOf<DeviceKernelReport?>(null) }
    var scanning by remember { mutableStateOf(false) }

    var selectedKind by remember { mutableStateOf(BridgeKind.CUSTOM_SU_BINARY) }
    var targetInput by remember { mutableStateOf("/data/local/tmp/su") }
    var useMountMaster by remember { mutableStateOf(true) }
    var abstractSocket by remember { mutableStateOf(false) }
    var busyBridge by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }

    // Initial load: collect device diagnostics and restore saved input hints off the UI thread.
    LaunchedEffect(Unit) {
        scanning = true
        val (loadedReport, saved) = withContext(Dispatchers.IO) {
            val savedCfg = TempRootBridge.loadSaved(context)
            val diag = TempRootDiagnostics.collect(context)
            diag to savedCfg
        }
        report = loadedReport
        if (saved.kind != BridgeKind.NONE && saved.target.isNotBlank()) {
            selectedKind = saved.kind
            targetInput = saved.target
            useMountMaster = saved.useMountMaster
            abstractSocket = saved.abstractSocket
        }
        scanning = false
    }

    // Keep diagnostics aligned when RootSandboxManager status updates.
    LaunchedEffect(rootSnapshot.status, rootSnapshot.providerId, rootSnapshot.lastCheckedAtMs) {
        if (report != null && !scanning) {
            report = withContext(Dispatchers.IO) { TempRootDiagnostics.collect(context) }
        }
    }

    fun rescanDiagnostics() {
        if (scanning) return
        scope.launch {
            scanning = true
            val refreshed = withContext(Dispatchers.IO) {
                RootSandboxManager.refresh(context)
                TempRootDiagnostics.collect(context)
            }
            report = refreshed
            scanning = false
        }
    }

    SettingsScaffold(
        title = if (zh) "内核体检与临时 Root 桥接" else "Kernel Diagnostics & Temp Root",
        onBack = onBack,
        actions = {
            IconButton(
                shapes = androidx.compose.material3.IconButtonDefaults.shapes(),
                onClick = { rescanDiagnostics() },
                enabled = !scanning,
            ) {
                if (scanning) {
                    com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = if (zh) "重新体检" else "Re-scan",
                    )
                }
            }
        },
    ) {
        // =====================================================================
        // Section 1: Device Kernel & Compatibility Diagnostics
        // =====================================================================
        SettingsSection(
            header = if (zh) "设备内核与兼容性体检面板" else "Device Kernel Diagnostics",
            footer = if (zh) {
                "基于实机内核版本、GKI/KMI 分支、Bootloader 解锁状态与 SELinux 模式自动评估兼容生态。"
            } else {
                "Evaluates official open-source root & bridge compatibility from live kernel, KMI, Bootloader, and SELinux state."
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val currentReport = report
                if (currentReport == null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (zh) "正在采集内核与系统属性..." else "Collecting kernel & system diagnostics...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    // Top status chips: GKI/KMI, Bootloader, Sandbox
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val gkiLabel = if (currentReport.kernel.isGki) {
                            "GKI · ${currentReport.kernel.gkiBranch.ifBlank { "${currentReport.kernel.major}.${currentReport.kernel.minor}" }}"
                        } else {
                            val ver = currentReport.kernel.gkiBranch.ifBlank { "?" }
                            if (zh) "非 GKI · $ver" else "Non-GKI · $ver"
                        }
                        DiagnosticStatusChip(
                            text = gkiLabel,
                            containerColor = if (currentReport.kernel.isGki) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            },
                            contentColor = if (currentReport.kernel.isGki) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )

                        val blUnlocked = currentReport.isBootloaderUnlocked
                        DiagnosticStatusChip(
                            text = if (blUnlocked) {
                                if (zh) "Bootloader 已解锁" else "BL Unlocked"
                            } else {
                                if (zh) "Bootloader 未解锁" else "BL Locked"
                            },
                            containerColor = if (blUnlocked) {
                                Color(0xFF1B873F).copy(alpha = 0.16f)
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            contentColor = if (blUnlocked) {
                                Color(0xFF1B873F)
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                        )

                        val isRoot = rootSnapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT
                        DiagnosticStatusChip(
                            text = when (rootSnapshot.status) {
                                SandboxRuntimeStatus.ACTIVE_ROOT ->
                                    if (zh) "Root 沙盒已接管" else "Root Sandbox Active"
                                SandboxRuntimeStatus.STANDARD_PROOT ->
                                    if (zh) "标准 PRoot 沙盒" else "Standard PRoot"
                                SandboxRuntimeStatus.CHECKING ->
                                    if (zh) "检测中..." else "Probing..."
                            },
                            containerColor = if (isRoot) {
                                Color(0xFF1B873F).copy(alpha = 0.16f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            },
                            contentColor = if (isRoot) {
                                Color(0xFF1B873F)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    // Hardware & Kernel fingerprint key-values
                    DiagnosticRow(
                        label = if (zh) "设备型号" else "Device",
                        value = "${currentReport.brand} ${currentReport.model} (${currentReport.device})",
                    )
                    DiagnosticRow(
                        label = if (zh) "芯片 / 架构 / 页" else "SoC / ABI / Page",
                        value = "${currentReport.soc} · ${currentReport.abi} · ${currentReport.pageSizeKb}KB",
                    )
                    DiagnosticRow(
                        label = if (zh) "系统 / 补丁" else "Android / Patch",
                        value = "Android ${currentReport.androidRelease} (API ${currentReport.sdkInt}) · ${currentReport.securityPatch}",
                    )
                    DiagnosticRow(
                        label = "Build ID",
                        value = currentReport.buildDisplayId,
                        monospace = true,
                    )
                    DiagnosticRow(
                        label = "uname -r",
                        value = currentReport.kernel.raw.ifBlank { "unknown" },
                        monospace = true,
                    )
                    DiagnosticRow(
                        label = if (zh) "命中窗口" else "Kernel Windows",
                        value = if (currentReport.eligibleRoutes.isEmpty()) {
                            if (zh) "无已知临时 Root 窗口" else "No known temp-root window"
                        } else {
                            currentReport.eligibleRoutes.joinToString(" · ") { it.shortLabel }
                        },
                    )
                    DiagnosticRow(
                        label = "Bootloader",
                        value = "verified=${currentReport.verifiedBootState}, flashLocked=${currentReport.flashLocked}",
                        monospace = true,
                    )
                    DiagnosticRow(
                        label = "SELinux",
                        value = currentReport.selinuxMode,
                    )
                    DiagnosticRow(
                        label = if (zh) "当前通道" else "Active Channel",
                        value = buildString {
                            append(
                                rootSnapshot.providerName.ifBlank {
                                    if (zh) "无 Root (PRoot)" else "No Root (PRoot)"
                                },
                            )
                            if (currentReport.shizukuReady) {
                                append(if (currentReport.suiDetected) " · Sui" else " · Shizuku")
                            }
                        },
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(
                            shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                            onClick = { rescanDiagnostics() },
                            enabled = !scanning,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (zh) "重新体检" else "Re-scan")
                        }
                    }
                }
            }
        }

        // =====================================================================
        // Section 2: Matched Temporary-Root Projects & AI Collaboration
        // =====================================================================
        val matchedCount = report?.matchedProjects?.size ?: 0
        SettingsSection(
            header = if (zh) {
                if (report != null && matchedCount > 0) {
                    "匹配到的临时 Root 项目 ($matchedCount)"
                } else {
                    "匹配到的临时 Root 项目"
                }
            } else {
                if (report != null && matchedCount > 0) {
                    "Matched Temp-Root Projects ($matchedCount)"
                } else {
                    "Matched Temp-Root Projects"
                }
            },
            footer = if (zh) {
                "仅展示与本机型号、品牌、内核补丁窗口或 Bootloader 状态精确匹配的临时 Root 项目；点击「发给 AI 辅助适配」将携带完整指纹核对上游支持表。"
            } else {
                "Shows only temporary-root projects specifically matched to this device's model, brand, kernel patch window, or Bootloader state."
            },
        ) {
            val currentReport = report
            if (currentReport == null) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (zh) "等待体检完成后按本机指纹精确匹配..." else "Waiting for diagnostics scan...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (currentReport.matchedProjects.isEmpty()) {
                NoMatchedTempRootCard(
                    report = currentReport,
                    zh = zh,
                    onAskAiSearch = {
                        val prompt = TempRootDiagnostics.buildAiSearchPrompt(
                            report = currentReport,
                            isZh = zh,
                        )
                        val title = if (zh) "检索临时 Root 兼容项目" else "Search Temp-Root Compatibility"
                        onLaunchAiChat(prompt, title)
                    },
                    onOpenTracker = {
                        runCatching {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(TempRootDiagnostics.UPSTREAM_TRACKER_URL))
                            context.startActivity(intent)
                        }.onFailure {
                            Toast.makeText(
                                context,
                                if (zh) "无法打开浏览器" else "Unable to open URL",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    currentReport.matchedProjects.forEach { project ->
                        MatchedProjectCard(
                            project = project,
                            zh = zh,
                            onAskAi = {
                                val prompt = TempRootDiagnostics.buildAiAssistantPrompt(
                                    report = currentReport,
                                    project = project,
                                    isZh = zh,
                                )
                                onLaunchAiChat(prompt, project.name)
                            },
                            onOpenRepo = {
                                runCatching {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(project.repoUrl))
                                    context.startActivity(intent)
                                }.onFailure {
                                    Toast.makeText(
                                        context,
                                        if (zh) "无法打开浏览器: ${project.repoUrl}" else "Unable to open URL",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        )
                    }
                }
            }
        }

        // =====================================================================
        // Section 3: External Temporary Root Bridge Hot-Takeover
        // =====================================================================
        SettingsSection(
            header = if (zh) "外部临时 Root 通道热接管" else "External Temp-Root Bridge",
            footer = if (zh) {
                "连接你自行部署的临时 su / ksud 路径或本地 Unix Socket 守护进程（优先级 200），无需重启 App 即可热接管 Root 沙盒；安全断开后会平滑回落到标准 PRoot。"
            } else {
                "Attach your own temporary su/ksud binary or local Unix socket daemon (priority 200) for hot Root Sandbox takeover. Disconnecting safely falls back to Standard PRoot."
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Active bridge status banner
                val isBridgeConnected = bridgeConfig.kind != BridgeKind.NONE
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isBridgeConnected) {
                        Color(0xFF1B873F).copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = if (isBridgeConnected) Icons.Filled.CheckCircle else Icons.Outlined.Shield,
                            contentDescription = null,
                            tint = if (isBridgeConnected) Color(0xFF1B873F) else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isBridgeConnected) {
                                    if (zh) "外部临时 Root 桥接已连接" else "External Temp-Root Bridge Active"
                                } else {
                                    if (zh) "未连接外部临时 Root 桥接" else "No External Temp-Root Bridge Connected"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isBridgeConnected) Color(0xFF1B873F) else MaterialTheme.colorScheme.onSurface,
                            )
                            if (isBridgeConnected) {
                                Text(
                                    text = "${bridgeConfig.label} · ${bridgeConfig.target}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                // Bridge mode selector
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = selectedKind == BridgeKind.CUSTOM_SU_BINARY,
                        onClick = {
                            selectedKind = BridgeKind.CUSTOM_SU_BINARY
                            if (targetInput.isBlank() || targetInput in SOCKET_QUICK_ADDRESSES) {
                                targetInput = SU_QUICK_PATHS.first()
                            }
                        },
                        label = {
                            Text(
                                text = if (zh) "自定义 su / ksud 路径" else "Custom su / ksud Path",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Terminal,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    FilterChip(
                        selected = selectedKind == BridgeKind.UNIX_SOCKET,
                        onClick = {
                            selectedKind = BridgeKind.UNIX_SOCKET
                            if (targetInput.isBlank() || targetInput in SU_QUICK_PATHS) {
                                targetInput = SOCKET_QUICK_ADDRESSES.first()
                                abstractSocket = false
                            }
                        },
                        label = {
                            Text(
                                text = if (zh) "本地 Unix Socket" else "Local Unix Socket",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }

                // Target path / socket address input
                OutlinedTextField(
                    value = targetInput,
                    onValueChange = { targetInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = {
                        Text(
                            if (selectedKind == BridgeKind.CUSTOM_SU_BINARY) {
                                if (zh) "su / ksud 可执行文件路径" else "su / ksud Executable Path"
                            } else {
                                if (zh) "Unix Socket 路径或抽象名称" else "Unix Socket Path or Abstract Name"
                            },
                        )
                    },
                    placeholder = {
                        Text(
                            if (selectedKind == BridgeKind.CUSTOM_SU_BINARY) {
                                "/data/local/tmp/su"
                            } else if (abstractSocket) {
                                "openminis_rootd"
                            } else {
                                "/data/local/tmp/rootd.sock"
                            },
                            fontFamily = FontFamily.Monospace,
                        )
                    },
                )

                // Quick-fill chips
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val presets = if (selectedKind == BridgeKind.CUSTOM_SU_BINARY) {
                        SU_QUICK_PATHS
                    } else {
                        SOCKET_QUICK_ADDRESSES
                    }
                    presets.forEach { preset ->
                        SuggestionChip(
                            onClick = {
                                targetInput = preset
                                if (selectedKind == BridgeKind.UNIX_SOCKET) {
                                    abstractSocket = !preset.startsWith("/")
                                }
                            },
                            label = {
                                Text(
                                    text = preset,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }

                // Mode-specific toggle
                if (selectedKind == BridgeKind.CUSTOM_SU_BINARY) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (zh) "启用 Mount-Master (-mm)" else "Use Mount-Master (-mm)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (zh) {
                                    "挂载全局宿主机命名空间，失败时自动回退标准 -c 模式"
                                } else {
                                    "Access global Android mount namespace; auto-falls back to -c if unsupported"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            thumbContent = com.openminis.app.ui.components.minisSwitchThumb(useMountMaster),
                            checked = useMountMaster,
                            onCheckedChange = { useMountMaster = it },
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (zh) "抽象命名空间 (Abstract Socket)" else "Abstract Socket Namespace",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (zh) {
                                    "开启后连接 Linux 抽象套接字 (@name)，关闭则连接文件系统路径"
                                } else {
                                    "Enable for Linux abstract sockets (@name); disable for filesystem paths"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            thumbContent = com.openminis.app.ui.components.minisSwitchThumb(abstractSocket),
                            checked = abstractSocket,
                            onCheckedChange = { abstractSocket = it },
                        )
                    }
                }

                // Connect / Disconnect actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                        onClick = {
                            if (busyBridge) return@Button
                            scope.launch {
                                busyBridge = true
                                feedbackMessage = null
                                val result = if (selectedKind == BridgeKind.CUSTOM_SU_BINARY) {
                                    TempRootBridge.connectCustomSu(
                                        context = context,
                                        binaryPath = targetInput,
                                        label = if (zh) "临时 Root (su)" else "Temp Root (su)",
                                        useMountMaster = useMountMaster,
                                    )
                                } else {
                                    TempRootBridge.connectUnixSocket(
                                        context = context,
                                        socketAddress = targetInput,
                                        abstractNamespace = abstractSocket,
                                        label = if (zh) "临时 Root (Socket)" else "Temp Root (Socket)",
                                    )
                                }
                                result.onSuccess { snap ->
                                    feedbackIsError = false
                                    feedbackMessage = if (zh) {
                                        "已热接管 Root 沙盒 (uid=${snap.uid}, 通道=${snap.providerName})"
                                    } else {
                                        "Root Sandbox active (uid=${snap.uid}, provider=${snap.providerName})"
                                    }
                                    report = withContext(Dispatchers.IO) {
                                        TempRootDiagnostics.collect(context)
                                    }
                                }.onFailure { err ->
                                    feedbackIsError = true
                                    feedbackMessage = err.message ?: if (zh) "连接失败" else "Connection failed"
                                }
                                busyBridge = false
                            }
                        },
                        enabled = !busyBridge && targetInput.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        if (busyBridge) {
                            com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                                modifier = Modifier.size(16.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = if (zh) "连接并热接管沙盒" else "Connect & Take Over",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (isBridgeConnected) {
                        OutlinedButton(
                            shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                            onClick = {
                                if (busyBridge) return@OutlinedButton
                                scope.launch {
                                    busyBridge = true
                                    feedbackMessage = null
                                    val snap = TempRootBridge.disconnect(context)
                                    feedbackIsError = false
                                    feedbackMessage = if (zh) {
                                        "已安全断开临时 Root，当前模式: ${snap.status.name}"
                                    } else {
                                        "Safely disconnected temp root; current mode: ${snap.status.name}"
                                    }
                                    report = withContext(Dispatchers.IO) {
                                        TempRootDiagnostics.collect(context)
                                    }
                                    busyBridge = false
                                }
                            },
                            enabled = !busyBridge,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.LinkOff,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (zh) "安全断开临时 Root" else "Disconnect")
                        }
                    }
                }

                // Inline status feedback
                feedbackMessage?.let { msg ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (feedbackIsError) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            Color(0xFF1B873F).copy(alpha = 0.14f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (feedbackIsError) Icons.Outlined.Info else Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = if (feedbackIsError) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    Color(0xFF1B873F)
                                },
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (feedbackIsError) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun DiagnosticStatusChip(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
private fun NoMatchedTempRootCard(
    report: DeviceKernelReport,
    zh: Boolean,
    onAskAiSearch: () -> Unit,
    onOpenTracker: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = if (zh) "当前设备暂无精确匹配的临时 Root 项目" else "No Exact Temp-Root Project Matched",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = if (zh) {
                "根据本机型号 (${report.brand} ${report.model})、内核 (${report.kernel.raw.ifBlank { "unknown" }}) 与 Bootloader 状态，未命中本地规则库中的具体临时 Root 窗口。为避免干扰，已隐藏所有无关项目。"
            } else {
                "No specific temporary-root project matched ${report.brand} ${report.model} (${report.kernel.raw.ifBlank { "unknown" }}) in the current Bootloader state. Unrelated projects are hidden."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                onClick = onAskAiSearch,
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (zh) "发给 AI 检索最新适配" else "Ask AI to Search",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(shapes = androidx.compose.material3.ButtonDefaults.shapes(), onClick = onOpenTracker) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (zh) "社区列表" else "Index")
            }
        }
    }
}

@Composable
private fun MatchedProjectCard(
    project: RootEcosystemProject,
    zh: Boolean,
    onAskAi: () -> Unit,
    onOpenRepo: () -> Unit,
) {
    val (badgeLabel, badgeContainer, badgeContent) = when (project.matchLevel) {
        CompatibilityMatchLevel.EXACT_DEVICE -> Triple(
            if (zh) "机型精配" else "Exact Device",
            Color(0xFF1B873F).copy(alpha = 0.16f),
            Color(0xFF1B873F),
        )
        CompatibilityMatchLevel.BRAND_KERNEL -> Triple(
            if (zh) "品牌+内核" else "Brand + Kernel",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        CompatibilityMatchLevel.TETHERED_TEMP_BOOT -> Triple(
            if (zh) "BL 临时引导" else "BL Temp-Boot",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        CompatibilityMatchLevel.KERNEL_GENERIC -> Triple(
            if (zh) "内核候选" else "Kernel Match",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )
    }

    val categoryLabel = when (project.category) {
        ProjectCategory.ON_DEVICE_TEMP_ROOT -> if (zh) "设备端" else "On-Device"
        ProjectCategory.SHIZUKU_TEMP_ROOT -> "Shizuku"
        ProjectCategory.ADB_PC_TEMP_ROOT -> "PC ADB"
        ProjectCategory.TETHERED_TEMP_BOOT -> "Fastboot"
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Memory,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = project.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                DiagnosticStatusChip(
                    text = badgeLabel,
                    containerColor = badgeContainer,
                    contentColor = badgeContent,
                )
            }

            Text(
                text = "$categoryLabel · ${project.routeLabel} · ${if (zh) project.transportLabelZh else project.transportLabelEn}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )

            Text(
                text = if (zh) project.summaryZh else project.summaryEn,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (zh) project.reasonZh else project.reasonEn,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Text(
                text = project.repoUrl,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                    onClick = onAskAi,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Filled.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (zh) "发给 AI 辅助适配" else "Ask AI",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(shapes = androidx.compose.material3.ButtonDefaults.shapes(), onClick = onOpenRepo) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (zh) "打开项目" else "Repo")
                }
            }
        }
    }
}
