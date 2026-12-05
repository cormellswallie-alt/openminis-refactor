package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.BatteryFull
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Feedback
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderShared
import androidx.compose.material.icons.outlined.FrontHand
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Handyman
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.openminis.app.ui.theme.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.openminis.app.ui.theme.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.BuildConfig
import com.openminis.app.R
import com.openminis.app.ui.components.ExpressiveArticulatedSeam
import com.openminis.app.ui.components.openExternalUrl
import com.openminis.app.ui.theme.ExpressiveTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onProvidersClick: () -> Unit,
    onModelGroupsClick: () -> Unit,
    onRootfsClick: () -> Unit = {},
    onBackupClick: () -> Unit = {},
    onEnvVarsClick: () -> Unit = {},
    onSkillsClick: () -> Unit = {},
    onTerminalClick: () -> Unit = {},
    onMemoryClick: () -> Unit = {},
    /** [T-p2-agent-settings] Settings › Agents (delegation on/off), below Memory. */
    onAgentsClick: () -> Unit = {},
    onAgentToolsClick: () -> Unit = {},
    // [T-mcp-integration-android] MCP Integrations page, listed directly below
    // Memory. Default no-op for callers that haven't wired the route yet.
    onMcpClick: () -> Unit = {},
    // [T-soul-md] Soul settings page lives between Skills and Memory in the
    // Agent Runtime section; default no-op for callers that haven't wired
    // the route yet.
    onSoulClick: () -> Unit = {},
    onPermissionsClick: () -> Unit = {},
    onPacketCaptureClick: () -> Unit = {},
    onTempRootClick: () -> Unit = {},
    onUsageClick: () -> Unit = {},
    onAppearanceClick: () -> Unit = {},
    onLogsClick: () -> Unit = {},
    // T219-2: Mount External Folders entry. Default no-op for any caller
    // that hasn't wired the route yet.
    onMountedFoldersClick: () -> Unit = {},
    // T235: Shared Folders entry (Shared / Skills / Memory). Default no-op
    // for back-compat with callers wired before T235.
    onSharedFoldersClick: () -> Unit = {},
    // T50: Background & Notifications screen (battery optimisation +
    // OEM autostart guidance). Default no-op so older callers/tests
    // don't need to be retrofitted.
    onBackgroundClick: () -> Unit = {},
    onAboutClick: () -> Unit = {},
    onTutorialClick: () -> Unit = {},
) {
    val context = LocalContext.current
    var showFeedbackSheet by remember { mutableStateOf(false) }

    val accentPrimary = MaterialTheme.colorScheme.primary
    val accentSecondary = MaterialTheme.colorScheme.secondary
    val accentTertiary = MaterialTheme.colorScheme.tertiary

    SettingsScaffold(
        title = stringResource(R.string.settings_title),
        onBack = onBack,
    ) {
        // -- Models & Usage --
        SettingsSection {
            SettingsRow(
                icon = Icons.Outlined.Lock,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_manage_providers),
                onClick = onProvidersClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Settings,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_model_groups),
                onClick = onModelGroupsClick,
            )
            SettingsRow(
                icon = Icons.Outlined.BarChart,
                iconColor = accentTertiary,
                title = stringResource(R.string.settings_token_usage),
                onClick = onUsageClick,
                showDivider = false,
            )
        }

        // -- Agent Runtime --
        // [T-android-settings-runtime-order] Preserves capability -> identity -> connectivity order:
        // Agent Tools, Sub Agents, Skills, Soul, Memory, MCP, Environment Variables.
        SettingsSection {
            SettingsRow(
                icon = Icons.Outlined.Handyman,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_agent_tools),
                onClick = onAgentToolsClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Groups,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_agents),
                onClick = onAgentsClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Extension,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_skills),
                onClick = onSkillsClick,
            )
            SettingsRow(
                icon = Icons.Outlined.AutoAwesome,
                iconColor = accentTertiary,
                title = stringResource(R.string.settings_soul),
                onClick = onSoulClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Psychology,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_memory),
                onClick = onMemoryClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Dashboard,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_mcp),
                onClick = onMcpClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Terminal,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_env_vars),
                onClick = onEnvVarsClick,
                showDivider = false,
            )
        }

        // -- Experience & Permissions --
        SettingsSection {
            SettingsRow(
                icon = Icons.Outlined.Palette,
                iconColor = accentTertiary,
                title = stringResource(R.string.settings_section_appearance),
                onClick = onAppearanceClick,
            )
            SettingsRow(
                icon = Icons.Outlined.BatteryFull,
                iconColor = accentTertiary,
                title = stringResource(R.string.bg_section_header),
                onClick = onBackgroundClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Shield,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_section_permissions),
                onClick = onPermissionsClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Radar,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_packet_capture_title),
                onClick = onPacketCaptureClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Lock,
                iconColor = accentTertiary,
                title = stringResource(R.string.settings_temp_root_title),
                onClick = onTempRootClick,
                showDivider = false,
            )
        }

        // -- Storage & Data --
        SettingsSection {
            SettingsRow(
                icon = Icons.Outlined.Inventory2,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_section_storage),
                onClick = onRootfsClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Folder,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_shared_folders),
                onClick = onSharedFoldersClick,
            )
            SettingsRow(
                icon = Icons.Outlined.FolderShared,
                iconColor = accentTertiary,
                title = stringResource(R.string.settings_mount_external_folders),
                onClick = onMountedFoldersClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Backup,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_backup_restore),
                onClick = onBackupClick,
            )
            SettingsRow(
                icon = Icons.Outlined.Description,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_section_logs),
                onClick = onLogsClick,
                showDivider = false,
            )
        }

        // -- About --
        SettingsSection {
            SettingsRow(
                icon = Icons.Outlined.Info,
                iconColor = accentPrimary,
                title = stringResource(R.string.settings_about_minis),
                onClick = onAboutClick,
            )
            SettingsRow(
                icon = Icons.Outlined.FrontHand,
                iconColor = accentSecondary,
                title = stringResource(R.string.settings_privacy_policy),
                onClick = { openExternalUrl(context, "https://openminis.github.io/privacy-policy.html") },
            )
            SettingsRow(
                icon = Icons.Outlined.Feedback,
                iconColor = accentTertiary,
                title = stringResource(R.string.settings_feedback),
                onClick = { showFeedbackSheet = true },
                showDivider = false,
            )
        }

        // -- Feature Guide Entry --
        Spacer(Modifier.height(16.dp))
        Surface(
            onClick = onTutorialClick,
            shape = RoundedCornerShape(ExpressiveTokens.OuterGroupRadius),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MenuBook,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Text(
                    text = stringResource(R.string.settings_tutorial_button_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
    }

    if (showFeedbackSheet) {
        ModalBottomSheet(
            onDismissRequest = { showFeedbackSheet = false },
            shape = RoundedCornerShape(
                topStart = ExpressiveTokens.SheetTopRadius,
                topEnd = ExpressiveTokens.SheetTopRadius,
            ),
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 28.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_feedback),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(ExpressiveTokens.OuterGroupRadius))
                        .background(com.openminis.app.ui.theme.expressiveCardColor()),
                ) {
                    FeedbackSheetItem(
                        icon = Icons.Outlined.BugReport,
                        iconColor = MaterialTheme.colorScheme.error,
                        title = stringResource(R.string.settings_submit_github_issues),
                        showDivider = true,
                        onClick = {
                            showFeedbackSheet = false
                            openExternalUrl(context, buildBugReportUrl())
                        },
                    )
                    FeedbackSheetItem(
                        icon = Icons.AutoMirrored.Outlined.Send,
                        iconColor = MaterialTheme.colorScheme.primary,
                        title = stringResource(R.string.settings_feedback_telegram),
                        showDivider = true,
                        onClick = {
                            showFeedbackSheet = false
                            openExternalUrl(context, "https://t.me/+2NzhOJuzRyI1YmM1")
                        },
                    )
                    FeedbackSheetItem(
                        icon = Icons.Outlined.Email,
                        iconColor = MaterialTheme.colorScheme.tertiary,
                        title = stringResource(R.string.settings_feedback_email),
                        showDivider = false,
                        onClick = {
                            showFeedbackSheet = false
                            openExternalUrl(context, buildFeedbackMailto())
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedbackSheetItem(
    icon: ImageVector,
    iconColor: Color,
    title: String,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    val (badgeBg, badgeFg) = expressiveIconBadgeColors(iconColor)
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(badgeBg, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = badgeFg,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(14.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (showDivider) {
            ExpressiveArticulatedSeam()
        }
    }
}

/**
 * Build the GitHub Issues "new bug report" URL with the body pre-filled
 * from the existing bug-report template.
 */
private fun buildBugReportUrl(): String {
    val osVersion = android.os.Build.VERSION.RELEASE
    val sdkInt = android.os.Build.VERSION.SDK_INT
    val versionName = BuildConfig.VERSION_NAME
    val versionCode = BuildConfig.VERSION_CODE
    val manufacturer = android.os.Build.MANUFACTURER
    val model = android.os.Build.MODEL

    val body = """
        ## 📝 Problem Summary

        <!-- Briefly describe the issue you encountered -->


        ## 📱 Basic Information

        | Field | Value |
        |-------|-------|
        | Platform | Android |
        | OS Version | Android $osVersion (API $sdkInt) |
        | Minis Version | $versionName (build $versionCode) |
        | Device Model | $manufacturer $model |

        ## 🔁 Steps to Reproduce

        1.
        2.
        3.

        ## ❌ Error Details

        ```
        paste error here
        ```

        ## ✅ Expected Behavior



        ## 🗂️ Additional Information

    """.trimIndent()

    val encodedBody = java.net.URLEncoder.encode(body, "UTF-8")
    val title = java.net.URLEncoder.encode("[Bug] ", "UTF-8")
    return "https://github.com/OpenMinis/OpenMinis/issues/new" +
        "?template=bug_report.md" +
        "&title=$title" +
        "&body=$encodedBody"
}

/**
 * Compose a `mailto:` URL with a prefilled subject and body that include
 * app version, Android version, and device model.
 */
private fun buildFeedbackMailto(): String {
    val body = """
        Please describe your feedback:


        ---
        App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})
        Android Version: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})
        Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}

        Screenshot (optional): Please attach a screenshot if relevant.
    """.trimIndent()
    val subject = java.net.URLEncoder.encode("Minis Feedback", "UTF-8")
    val encodedBody = java.net.URLEncoder.encode(body, "UTF-8")
    return "mailto:dev@openminis.app?subject=$subject&body=$encodedBody"
}
