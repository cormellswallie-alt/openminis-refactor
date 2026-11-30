package com.openminis.app.ui.capture

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.capture.CaInstallStatus
import com.openminis.app.capture.CapturedHttpFlow
import com.openminis.app.capture.CapturedPacket
import com.openminis.app.capture.MitmCaptureConfig
import com.openminis.app.capture.MitmProxyServer
import com.openminis.app.capture.PacketCaptureManager
import com.openminis.app.capture.PcapCaptureConfig
import com.openminis.app.sandbox.root.RootSandboxManager
import com.openminis.app.sandbox.root.SandboxRuntimeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val PCAP_PROTOCOLS = listOf("all", "tcp", "udp", "icmp")

@Composable
private fun isZhLocale(): Boolean {
    val locales = LocalConfiguration.current.locales
    val lang = if (!locales.isEmpty) locales.get(0)?.language else null
    return lang.equals("zh", ignoreCase = true)
}

/**
 * Real Packet Capture center providing:
 * - Root status gate & one-tap system CA trust installation (Android 14+ APEX + legacy cacerts)
 * - Tab 0: Transparent HTTPS MITM decryption with live flow list, detail sheet & Copy cURL
 * - Tab 1: Raw L3/L4 PCAP capture (`libminis_pcap.so` / `tcpdump`) with BPF/interface/protocol filters
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PacketCaptureScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zh = isZhLocale()

    val rootSnapshot by RootSandboxManager.snapshot.collectAsStateWithLifecycle()
    val captureState by PacketCaptureManager.state.collectAsStateWithLifecycle()
    val rootActive = rootSnapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT

    var selectedTab by remember { mutableIntStateOf(0) }
    var busyCa by remember { mutableStateOf(false) }
    var busyMitm by remember { mutableStateOf(false) }
    var busyPcap by remember { mutableStateOf(false) }
    var busyRootProbe by remember { mutableStateOf(false) }

    // MITM filter state
    var mitmPackage by remember { mutableStateOf("") }
    var mitmPorts by remember { mutableStateOf("80,443") }
    var selectedFlow by remember { mutableStateOf<CapturedHttpFlow?>(null) }

    // PCAP filter state
    var selectedIface by remember { mutableStateOf("any") }
    var selectedProto by remember { mutableStateOf("all") }
    var pcapPort by remember { mutableStateOf("") }
    var pcapHost by remember { mutableStateOf("") }
    var pcapBpf by remember { mutableStateOf("") }
    var pcapPackage by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            PacketCaptureManager.init(context)
            PacketCaptureManager.refreshStatus()
            PacketCaptureManager.listInterfaces()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (zh) "真抓包" else "Packet Capture",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val subtitle = buildString {
                            append("MITM: ${captureState.flowCount}")
                            append(" · ")
                            append("PCAP: ${captureState.packetCount}")
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = if (zh) "返回" else "Back",
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { PacketCaptureManager.clearCaptured() }) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = if (zh) "清空" else "Clear",
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    RootSandboxManager.refresh(context)
                                    PacketCaptureManager.refreshStatus()
                                    PacketCaptureManager.listInterfaces()
                                }
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = if (zh) "刷新" else "Refresh",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Root gate banner when uid=0 root is unavailable
            if (!rootActive) {
                RootGateCard(
                    zh = zh,
                    probing = busyRootProbe,
                    detail = rootSnapshot.lastError,
                    onReprobe = {
                        if (!busyRootProbe) {
                            busyRootProbe = true
                            scope.launch {
                                try {
                                    RootSandboxManager.refresh(context)
                                    withContext(Dispatchers.IO) {
                                        PacketCaptureManager.refreshStatus()
                                        PacketCaptureManager.listInterfaces()
                                    }
                                } finally {
                                    busyRootProbe = false
                                }
                            }
                        }
                    },
                )
            }

            // System CA trust store status bar
            SystemCaCertificateBar(
                zh = zh,
                caStatus = captureState.caStatus,
                rootActive = rootActive,
                busy = busyCa,
                onInstall = {
                    if (!busyCa) {
                        busyCa = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    PacketCaptureManager.installSystemCa()
                                }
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
                                withContext(Dispatchers.IO) {
                                    PacketCaptureManager.uninstallSystemCa()
                                }
                            } finally {
                                busyCa = false
                            }
                        }
                    }
                },
            )

            // Last error banner (if any)
            captureState.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            // Mode Tabs
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = {
                        Text(
                            text = if (zh) "HTTPS 明文抓包 (MITM)" else "HTTPS MITM",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = {
                        Text(
                            text = if (zh) "底层 PCAP 抓包" else "Raw PCAP",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }

            if (selectedTab == 0) {
                MitmCaptureTab(
                    zh = zh,
                    rootActive = rootActive,
                    running = captureState.mitmRunning,
                    busy = busyMitm,
                    proxyPort = captureState.activeMitmConfig?.proxyPort ?: 0,
                    flowsPath = captureState.flowsPath,
                    flows = captureState.flows,
                    packageInput = mitmPackage,
                    onPackageChange = { mitmPackage = it },
                    portsInput = mitmPorts,
                    onPortsChange = { mitmPorts = it },
                    onStart = {
                        if (!busyMitm) {
                            busyMitm = true
                            val parsedPorts = parsePortsList(mitmPorts)
                            val cfg = MitmCaptureConfig(
                                ports = parsedPorts,
                                packageName = mitmPackage.trim(),
                            )
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        PacketCaptureManager.startMitm(cfg)
                                    }
                                } finally {
                                    busyMitm = false
                                }
                            }
                        }
                    },
                    onStop = {
                        if (!busyMitm) {
                            busyMitm = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        PacketCaptureManager.stopMitm()
                                    }
                                } finally {
                                    busyMitm = false
                                }
                            }
                        }
                    },
                    onSelectFlow = { selectedFlow = it },
                )
            } else {
                val ifaceChoices = remember(captureState.interfaces) {
                    buildList {
                        add("any")
                        captureState.interfaces.forEach { info ->
                            if (info.name.isNotBlank() && info.name != "any" && info.name !in this) {
                                add(info.name)
                            }
                        }
                    }
                }
                PcapCaptureTab(
                    zh = zh,
                    rootActive = rootActive,
                    running = captureState.pcapRunning,
                    busy = busyPcap,
                    pcapPath = captureState.pcapPath,
                    packets = captureState.packets,
                    ifaceChoices = ifaceChoices,
                    selectedIface = selectedIface,
                    onSelectIface = { selectedIface = it },
                    selectedProto = selectedProto,
                    onSelectProto = { selectedProto = it },
                    portInput = pcapPort,
                    onPortChange = { pcapPort = it },
                    hostInput = pcapHost,
                    onHostChange = { pcapHost = it },
                    bpfInput = pcapBpf,
                    onBpfChange = { pcapBpf = it },
                    packageInput = pcapPackage,
                    onPackageChange = { pcapPackage = it },
                    onStart = {
                        if (!busyPcap) {
                            busyPcap = true
                            val cfg = PcapCaptureConfig(
                                iface = selectedIface,
                                port = pcapPort.trim().toIntOrNull() ?: 0,
                                host = pcapHost.trim(),
                                protocol = selectedProto,
                                bpfFilter = pcapBpf.trim(),
                                packageName = pcapPackage.trim(),
                            )
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        PacketCaptureManager.startPcap(cfg)
                                    }
                                } finally {
                                    busyPcap = false
                                }
                            }
                        }
                    },
                    onStop = {
                        if (!busyPcap) {
                            busyPcap = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        PacketCaptureManager.stopPcap()
                                    }
                                } finally {
                                    busyPcap = false
                                }
                            }
                        }
                    },
                    onCopyPath = { path ->
                        copyToClipboard(context, "PCAP Path", path)
                        Toast.makeText(
                            context,
                            if (zh) "已复制路径" else "Path copied",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }
    }

    // Flow inspection ModalBottomSheet
    selectedFlow?.let { flow ->
        HttpFlowDetailSheet(
            zh = zh,
            flow = flow,
            onDismiss = { selectedFlow = null },
            onCopyCurl = {
                val curl = MitmProxyServer.formatAsCurl(flow)
                copyToClipboard(context, "cURL", curl)
                Toast.makeText(
                    context,
                    if (zh) "已复制 cURL 命令" else "Copied cURL command",
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )
    }
}

@Composable
private fun RootGateCard(
    zh: Boolean,
    probing: Boolean,
    detail: String?,
    onReprobe: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = if (zh) "需要真实 Root (uid=0) 权限" else "Real Root (uid=0) Required",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                text = if (zh) {
                    "透明 iptables HTTPS 解密与 AF_PACKET 底层抓包需要 uid=0 Root 权限（Magisk / KernelSU / Sui / 临时 Root）。"
                } else {
                    "Transparent iptables HTTPS MITM and raw AF_PACKET capture require uid=0 root privileges."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = onReprobe,
                enabled = !probing,
            ) {
                if (probing) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (zh) "重新检测 Root" else "Re-probe Root")
            }
        }
    }
}

@Composable
private fun SystemCaCertificateBar(
    zh: Boolean,
    caStatus: CaInstallStatus,
    rootActive: Boolean,
    busy: Boolean,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
) {
    val installed = caStatus.installedInSystem
    val accent = if (installed) Color(0xFF1B873F) else MaterialTheme.colorScheme.tertiary

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (installed) Icons.Filled.CheckCircle else Icons.Outlined.Security,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (installed) {
                        if (zh) "系统 CA 证书已信任" else "System CA Installed"
                    } else {
                        if (zh) "系统 CA 证书未安装" else "System CA Not Installed"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val meta = buildString {
                    if (caStatus.certHash.isNotBlank()) {
                        append("${caStatus.certHash}.0")
                    }
                    if (caStatus.installMethod.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(caStatus.installMethod)
                    }
                    if (isEmpty() && caStatus.detail.isNotBlank()) {
                        append(caStatus.detail)
                    }
                }
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (installed) {
                OutlinedButton(
                    onClick = onUninstall,
                    enabled = rootActive && !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    } else {
                        Text(if (zh) "卸载 CA" else "Uninstall CA")
                    }
                }
            } else {
                Button(
                    onClick = onInstall,
                    enabled = rootActive && !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Text(if (zh) "安装系统 CA" else "Install System CA")
                    }
                }
            }
        }
    }
}

@Composable
private fun MitmCaptureTab(
    zh: Boolean,
    rootActive: Boolean,
    running: Boolean,
    busy: Boolean,
    proxyPort: Int,
    flowsPath: String?,
    flows: List<CapturedHttpFlow>,
    packageInput: String,
    onPackageChange: (String) -> Unit,
    portsInput: String,
    onPortsChange: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSelectFlow: (CapturedHttpFlow) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Filter controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = packageInput,
                onValueChange = onPackageChange,
                label = { Text(if (zh) "目标 App 包名 (可选)" else "Target Package (opt)") },
                singleLine = true,
                enabled = !running,
                modifier = Modifier.weight(1.4f),
            )
            OutlinedTextField(
                value = portsInput,
                onValueChange = onPortsChange,
                label = { Text(if (zh) "端口" else "Ports") },
                singleLine = true,
                enabled = !running,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.weight(0.8f),
            )
        }

        // Start / Stop button
        Button(
            onClick = if (running) onStop else onStart,
            enabled = (rootActive || running) && !busy,
            colors = if (running) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(
                    imageVector = if (running) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (running) {
                    if (zh) "停止 HTTPS MITM 抓包 (:$proxyPort)" else "Stop MITM Capture (:$proxyPort)"
                } else {
                    if (zh) "启动 HTTPS 明文抓包" else "Start HTTPS MITM Capture"
                },
            )
        }

        if (!flowsPath.isNullOrBlank()) {
            Text(
                text = "JSONL: $flowsPath",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Live HTTP/HTTPS flows list
        if (flows.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (running) {
                        if (zh) "正在监听 HTTPS/HTTP 流量..." else "Listening for HTTP/HTTPS traffic..."
                    } else {
                        if (zh) "暂无抓包请求，启动 MITM 后将实时显示明文流" else "No HTTP flows captured yet"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val reversed = remember(flows) { flows.asReversed() }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(items = reversed, key = { "${it.id}-${it.timestampMs}" }) { flow ->
                    HttpFlowCard(flow = flow, onClick = { onSelectFlow(flow) })
                }
            }
        }
    }
}

@Composable
private fun HttpFlowCard(
    flow: CapturedHttpFlow,
    onClick: () -> Unit,
) {
    val statusColor = statusCodeColor(flow.statusCode, flow.error != null)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Method badge
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = flow.method.ifBlank { "HTTP" },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                // Status code badge
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = statusColor.copy(alpha = 0.15f),
                ) {
                    Text(
                        text = if (flow.statusCode > 0) flow.statusCode.toString() else flow.statusReason.ifBlank { "ERR" },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                if (flow.scheme.equals("https", ignoreCase = true)) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = null,
                        tint = Color(0xFF1B873F),
                        modifier = Modifier.size(14.dp),
                    )
                }

                Text(
                    text = "${flow.host}${flow.path}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = flow.packageName.ifBlank { if (flow.uid >= 0) "uid:${flow.uid}" else flow.scheme },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${flow.durationMs}ms · ↑${formatBytes(flow.requestBytes)} ↓${formatBytes(flow.responseBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!flow.error.isNullOrBlank()) {
                Text(
                    text = flow.error,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HttpFlowDetailSheet(
    zh: Boolean,
    flow: CapturedHttpFlow,
    onDismiss: () -> Unit,
    onCopyCurl: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${flow.method} · ${if (flow.statusCode > 0) "${flow.statusCode} ${flow.statusReason}" else flow.statusReason}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Button(
                    onClick = onCopyCurl,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (zh) "复制 cURL" else "Copy cURL")
                }
            }

            SelectionContainer {
                Text(
                    text = flow.url,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Text(
                text = buildString {
                    append("${flow.durationMs}ms")
                    append(" · ↑${formatBytes(flow.requestBytes)} ↓${formatBytes(flow.responseBytes)}")
                    if (flow.packageName.isNotBlank()) append(" · ${flow.packageName}")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!flow.error.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = flow.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            HorizontalDivider()

            FlowDetailCodeBlock(
                title = if (zh) "请求头 (Request Headers)" else "Request Headers",
                content = formatHeadersMap(flow.requestHeaders),
            )

            FlowDetailCodeBlock(
                title = if (zh) "请求体 (Request Body)" else "Request Body",
                content = flow.requestBodyPreview.ifBlank { if (zh) "(空)" else "(empty)" },
            )

            FlowDetailCodeBlock(
                title = if (zh) "响应头 (Response Headers)" else "Response Headers",
                content = formatHeadersMap(flow.responseHeaders),
            )

            FlowDetailCodeBlock(
                title = if (zh) "响应体 (Response Body)" else "Response Body",
                content = flow.responseBodyPreview.ifBlank { if (zh) "(空)" else "(empty)" },
            )
        }
    }
}

@Composable
private fun FlowDetailCodeBlock(
    title: String,
    content: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            SelectionContainer {
                Text(
                    text = content,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
    }
}

@Composable
private fun PcapCaptureTab(
    zh: Boolean,
    rootActive: Boolean,
    running: Boolean,
    busy: Boolean,
    pcapPath: String?,
    packets: List<CapturedPacket>,
    ifaceChoices: List<String>,
    selectedIface: String,
    onSelectIface: (String) -> Unit,
    selectedProto: String,
    onSelectProto: (String) -> Unit,
    portInput: String,
    onPortChange: (String) -> Unit,
    hostInput: String,
    onHostChange: (String) -> Unit,
    bpfInput: String,
    onBpfChange: (String) -> Unit,
    packageInput: String,
    onPackageChange: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCopyPath: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Network interfaces chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (zh) "网卡:" else "Iface:",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ifaceChoices.forEach { iface ->
                FilterChip(
                    selected = selectedIface == iface,
                    onClick = { if (!running) onSelectIface(iface) },
                    enabled = !running,
                    label = { Text(iface, fontFamily = FontFamily.Monospace) },
                )
            }
        }

        // Protocol chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (zh) "协议:" else "Proto:",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PCAP_PROTOCOLS.forEach { proto ->
                FilterChip(
                    selected = selectedProto == proto,
                    onClick = { if (!running) onSelectProto(proto) },
                    enabled = !running,
                    label = { Text(proto.uppercase(Locale.US)) },
                )
            }
        }

        // Port & Host filter inputs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = portInput,
                onValueChange = onPortChange,
                label = { Text(if (zh) "端口" else "Port") },
                singleLine = true,
                enabled = !running,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.75f),
            )
            OutlinedTextField(
                value = hostInput,
                onValueChange = onHostChange,
                label = { Text(if (zh) "主机/IP" else "Host / IP") },
                singleLine = true,
                enabled = !running,
                modifier = Modifier.weight(1.25f),
            )
        }

        // BPF filter & target package inputs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = bpfInput,
                onValueChange = onBpfChange,
                label = { Text(if (zh) "BPF 过滤器 (可选)" else "BPF Filter (opt)") },
                singleLine = true,
                enabled = !running,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = packageInput,
                onValueChange = onPackageChange,
                label = { Text(if (zh) "目标包名 (可选)" else "Package (opt)") },
                singleLine = true,
                enabled = !running,
                modifier = Modifier.weight(1f),
            )
        }

        // Start / Stop PCAP button
        Button(
            onClick = if (running) onStop else onStart,
            enabled = (rootActive || running) && !busy,
            colors = if (running) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(
                    imageVector = if (running) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (running) {
                    if (zh) "停止 PCAP 抓包" else "Stop PCAP Capture"
                } else {
                    if (zh) "启动底层 PCAP 抓包" else "Start Raw PCAP Capture"
                },
            )
        }

        // Saved .pcap path banner
        if (!pcapPath.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onCopyPath(pcapPath) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "PCAP: $pcapPath",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = if (zh) "复制路径" else "Copy path",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        // Live CapturedPacket list
        if (packets.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (running) {
                        if (zh) "正在捕获底层数据包..." else "Capturing raw packets..."
                    } else {
                        if (zh) "暂无数据包，启动 PCAP 抓包后将实时滚动显示" else "No packets captured yet"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val reversed = remember(packets) { packets.asReversed() }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(items = reversed, key = { "${it.seq}-${it.timestampMs}" }) { packet ->
                    CapturedPacketRow(packet = packet)
                }
            }
        }
    }
}

@Composable
private fun CapturedPacketRow(packet: CapturedPacket) {
    val protoColor = when (packet.protocol.uppercase(Locale.US)) {
        "TCP" -> Color(0xFF1967D2)
        "UDP" -> Color(0xFF1B873F)
        "ICMP", "ICMPV6" -> Color(0xFFC77700)
        "ARP" -> Color(0xFF7B1FA2)
        else -> MaterialTheme.colorScheme.secondary
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = protoColor.copy(alpha = 0.14f),
                ) {
                    Text(
                        text = packet.protocol.ifBlank { "RAW" },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = protoColor,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                if (packet.direction.isNotBlank()) {
                    Text(
                        text = packet.direction.uppercase(Locale.US),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val endpoints = "${formatEndpoint(packet.srcIp, packet.srcPort)} -> ${formatEndpoint(packet.dstIp, packet.dstPort)}"
                Text(
                    text = endpoints,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Text(
                    text = "${packet.length}B",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (packet.flags.isNotBlank() || packet.packageName.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = packet.flags.ifBlank { packet.iface },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (packet.packageName.isNotBlank()) {
                        Text(
                            text = packet.packageName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (packet.preview.isNotBlank()) {
                Text(
                    text = packet.preview,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun statusCodeColor(statusCode: Int, hasError: Boolean): Color = when {
    hasError || statusCode >= 500 -> Color(0xFFC5221F)
    statusCode in 200..299 -> Color(0xFF1B873F)
    statusCode in 300..399 -> Color(0xFF1967D2)
    statusCode in 400..499 -> Color(0xFFC77700)
    else -> Color(0xFF5F6368)
}

private fun parsePortsList(raw: String): List<Int> =
    raw.split(',', ' ', ';')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it in 1..65535 }
        .distinct()
        .ifEmpty { listOf(80, 443) }

private fun formatHeadersMap(headers: Map<String, String>): String =
    if (headers.isEmpty()) {
        "(none)"
    } else {
        headers.entries.joinToString("\n") { (k, v) -> "$k: $v" }
    }

private fun formatEndpoint(ip: String, port: Int): String = when {
    ip.isBlank() && port <= 0 -> "-"
    port <= 0 -> ip
    ip.contains(':') -> "[$ip]:$port"
    else -> "$ip:$port"
}

private fun formatBytes(bytes: Int): String = when {
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
