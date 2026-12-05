package com.openminis.app.ui.sandbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.openminis.app.sandbox.root.RootSandboxManager
import com.openminis.app.sandbox.root.SandboxRuntimeStatus
import com.openminis.app.ui.components.SettingsSection
import kotlinx.coroutines.launch

private val HIGHLIGHTED_HOST_MOUNTS = listOf(
    "/host",
    "/system",
    "/data",
    "/sdcard",
    "/vendor",
    "/proc",
    "/sys",
)

@Composable
private fun isZhLocale(): Boolean {
    val locales = LocalConfiguration.current.locales
    val lang = if (!locales.isEmpty) locales.get(0)?.language else null
    return lang.equals("zh", ignoreCase = true)
}

/**
 * Displays live Root Sandbox detection status (Magisk / KernelSU / Sui / TempRoot),
 * mounted Android host directories, and quick actions to re-probe root or open the
 * Real Packet Capture center.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RootSandboxStatusCard(
    onOpenPacketCapture: () -> Unit = {},
    onOpenTempRoot: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by RootSandboxManager.snapshot.collectAsStateWithLifecycle()
    val zh = isZhLocale()
    var probing by remember { mutableStateOf(false) }

    val statusBadgeText = when (snapshot.status) {
        SandboxRuntimeStatus.ACTIVE_ROOT ->
            if (zh) "Root 权限沙盒 (uid=0 自动接管)" else "Root Sandbox (uid=0 Auto Takeover)"
        SandboxRuntimeStatus.STANDARD_PROOT ->
            if (zh) "标准 PRoot 沙盒" else "Standard PRoot Sandbox"
        SandboxRuntimeStatus.CHECKING ->
            if (zh) "正在检测 Root..." else "Probing Root..."
    }

    val (badgeContainer, badgeContent, badgeIcon) = when (snapshot.status) {
        SandboxRuntimeStatus.ACTIVE_ROOT -> Triple(
            Color(0xFF1B873F).copy(alpha = 0.14f),
            Color(0xFF1B873F),
            Icons.Filled.CheckCircle,
        )
        SandboxRuntimeStatus.STANDARD_PROOT -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Outlined.Shield,
        )
        SandboxRuntimeStatus.CHECKING -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            Icons.Filled.Security,
        )
    }

    SettingsSection(
        title = if (zh) "Root 权限沙盒与底层能力" else "Root Sandbox & Privileged Runtime",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Status badge pill
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = badgeContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (snapshot.status == SandboxRuntimeStatus.CHECKING || probing) {
                        com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                            modifier = Modifier.size(16.dp),
                            color = badgeContent,
                        )
                    } else {
                        Icon(
                            imageVector = badgeIcon,
                            contentDescription = null,
                            tint = badgeContent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Text(
                        text = statusBadgeText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeContent,
                    )
                }
            }

            // Provider & runtime diagnostics
            if (snapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT) {
                val providerLabel = snapshot.providerName
                    .ifBlank { snapshot.providerId.orEmpty() }
                    .ifBlank { "Root" }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DiagnosticRow(
                        label = if (zh) "Root 提供方" else "Provider",
                        value = "$providerLabel (uid=${snapshot.uid})",
                    )
                    if (!snapshot.suPath.isNullOrBlank()) {
                        DiagnosticRow(
                            label = if (zh) "su 路径" else "su Path",
                            value = snapshot.suPath.orEmpty(),
                            monospace = true,
                        )
                    }
                    if (snapshot.selinuxContext.isNotBlank()) {
                        DiagnosticRow(
                            label = "SELinux",
                            value = snapshot.selinuxContext,
                            monospace = true,
                        )
                    }
                }

                // Mounted Android host directories
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (zh) "已挂载 Android 宿主目录" else "Mounted Android Host Directories",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HIGHLIGHTED_HOST_MOUNTS.forEach { dir ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Text(
                                    text = dir,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            } else if (snapshot.status == SandboxRuntimeStatus.STANDARD_PROOT) {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(16.dp),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (zh) {
                                "未检测到可用 uid=0 Root（支持 Magisk / KernelSU / Sui / 临时 Root），当前使用用户态 PRoot 运行。"
                            } else {
                                "No active uid=0 root detected (Magisk / KernelSU / Sui / TempRoot). Running in standard PRoot mode."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!snapshot.lastError.isNullOrBlank()) {
                            Text(
                                text = snapshot.lastError.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                    onClick = {
                        if (!probing) {
                            probing = true
                            scope.launch {
                                try {
                                    RootSandboxManager.refresh(context)
                                } finally {
                                    probing = false
                                }
                            }
                        }
                    },
                    enabled = !probing,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (zh) "重新检测 Root" else "Re-probe Root",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Button(
                    shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                    onClick = onOpenPacketCapture,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.NetworkCheck,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (zh) "抓包设置" else "Capture Config",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                shapes = androidx.compose.material3.ButtonDefaults.shapes(),
                onClick = onOpenTempRoot,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Filled.Security,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (zh) "设备内核体检与临时 Root 桥接" else "Kernel Diagnostics & Temp Root Bridge",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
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
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
