package com.openminis.app.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CloseFullscreen
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Handyman
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openminis.app.BuildConfig
import com.openminis.app.R
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.model.ModelGroup
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.ui.components.MenuItemIcon
import com.openminis.app.ui.components.MinisIcons
import com.openminis.app.ui.components.MinisMenu
import com.openminis.app.ui.components.MinisMenuDivider
import com.openminis.app.ui.settings.SettingsSwitch
import com.openminis.app.ui.theme.ChatColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ChatScreenTopBar(
    overlays: ChatScreenOverlayState,
    availableGroups: List<ModelGroup>,
    coroutineScope: CoroutineScope,
    hasBackgroundImage: Boolean,
    isStreaming: Boolean,
    isTwoPane: Boolean,
    mcpRepository: MCPRepository?,
    memoryRepository: MemoryRepository?,
    modelName: String,
    modelPickerInteraction: MutableInteractionSource,
    onBack: () -> Unit,
    onBrowseChatFiles: () -> Unit,
    onNewChat: () -> Unit,
    onOpenTerminal: () -> Unit,
    onToggleSidebar: (() -> Unit)?,
    providerName: String,
    providerRepository: ProviderRepository,
    selectedGroupId: String?,
    selectedGroupName: String,
    sidebarCollapsed: Boolean,
    skillRepository: SkillRepository?,
    viewModel: ChatViewModel,
) {
    val editingSessionState = overlays.editingSessionState
    val showChatMenuState = overlays.showChatMenuState
    val showClearChatDialogState = overlays.showClearChatDialogState
    val showEnhancedCacheDialogState = overlays.showEnhancedCacheDialogState
    val showMcpsSheetState = overlays.showMcpsSheetState
    val showModelPickerState = overlays.showModelPickerState
    val showNewChatStopDialogState = overlays.showNewChatStopDialogState
    val showSkillsSheetState = overlays.showSkillsSheetState
    val showTokenUsageSheetState = overlays.showTokenUsageSheetState
    var showChatMenu by showChatMenuState
    var showNewChatStopDialog by showNewChatStopDialogState
    val rawSessionTitle by viewModel.sessionTitle.collectAsStateWithLifecycle()
    val displayTitle = rawSessionTitle
        .takeIf { it.isNotBlank() && it != ChatViewModel.UNTITLED_SESSION_TITLE }
        ?: stringResource(R.string.new_chat)

    TopAppBar(
        title = {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 17.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        coroutineScope.launch {
                            viewModel.loadSessionEntity()?.let { editingSessionState.value = it }
                        }
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        },
        navigationIcon = {
            ChatTopBarNavButton(
                isTwoPane = isTwoPane,
                sidebarCollapsed = sidebarCollapsed,
                onBack = onBack,
                onToggleSidebar = onToggleSidebar,
            )
        },
        actions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(end = 6.dp),
            ) {
                IconButton(
                    onClick = {
                        if (isStreaming) showNewChatStopDialog = true else onNewChat()
                    },
                    shapes = IconButtonDefaults.shapes(),
                    colors = IconButtonDefaults.iconButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        MinisIcons.SquareAndPencil,
                        contentDescription = stringResource(R.string.chat_menu_new_chat),
                        modifier = Modifier.size(20.dp),
                    )
                }
                Box {
                    IconButton(
                        onClick = { showChatMenu = true },
                        shapes = IconButtonDefaults.shapes(),
                        colors = IconButtonDefaults.iconButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = "More",
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    ChatTopBarOverflowMenu(
                        expanded = showChatMenu,
                        onDismiss = { showChatMenu = false },
                        isStreaming = isStreaming,
                        coroutineScope = coroutineScope,
                        viewModel = viewModel,
                        skillRepository = skillRepository,
                        mcpRepository = mcpRepository,
                        memoryRepository = memoryRepository,
                        onNewChat = onNewChat,
                        onOpenTerminal = onOpenTerminal,
                        onBrowseChatFiles = onBrowseChatFiles,
                        onEditSessionLoaded = { editingSessionState.value = it },
                        onShowNewChatStopDialog = { showNewChatStopDialog = true },
                        onShowClearChatDialog = { showClearChatDialogState.value = true },
                        onShowSkillsSheet = { showSkillsSheetState.value = true },
                        onShowMcpsSheet = { showMcpsSheetState.value = true },
                        onShowTokenUsageSheet = { showTokenUsageSheetState.value = true },
                        onShowBackgroundSheet = { overlays.showBackgroundSheetState.value = true },
                        onShowEnhancedCacheDialog = { showEnhancedCacheDialogState.value = true },
                    )
                }
            }
        },
        windowInsets = WindowInsets.statusBars,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = if (hasBackgroundImage) Color.Transparent else ChatColors.background,
            scrolledContainerColor = if (hasBackgroundImage) {
                MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.78f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        ),
        expandedHeight = 58.dp,
    )
}

@Composable
private fun ChatTopBarNavButton(
    isTwoPane: Boolean,
    sidebarCollapsed: Boolean,
    onBack: () -> Unit,
    onToggleSidebar: (() -> Unit)?,
) {
    val buttonColors = IconButtonDefaults.iconButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurface,
    )
    if (onToggleSidebar != null) {
        IconButton(
            onClick = onToggleSidebar,
            shapes = IconButtonDefaults.shapes(),
            colors = buttonColors,
            modifier = Modifier.padding(start = 4.dp).size(40.dp),
        ) {
            Icon(
                Icons.Filled.Menu,
                contentDescription = stringResource(
                    if (isTwoPane && !sidebarCollapsed) R.string.chat_hide_sidebar else R.string.chat_show_sidebar,
                ),
                modifier = Modifier.size(22.dp),
            )
        }
    } else {
        IconButton(
            onClick = onBack,
            shapes = IconButtonDefaults.shapes(),
            colors = buttonColors,
            modifier = Modifier.padding(start = 4.dp).size(40.dp),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(21.dp))
        }
    }
}

/**
 * Compact model-vendor & thinking-level pill strip positioned directly above
 * the composer deck so model switching stays one-thumb accessible without
 * crowding or clashing with the top app bar.
 */
@Composable
internal fun ChatComposerModelStrip(
    availableGroups: List<ModelGroup>,
    modelId: String,
    modelName: String,
    providerType: String,
    providerRepository: ProviderRepository,
    selectedGroupId: String?,
    selectedGroupName: String,
    modelPickerInteraction: MutableInteractionSource,
    viewModel: ChatViewModel,
    onOpenModelPicker: () -> Unit,
    onOpenThinkingSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val noFontPad = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false))
    val fallbackTrigger by viewModel.fallbackTrigger.collectAsStateWithLifecycle()
    val fallbackPulseAlpha = remember { Animatable(0f) }
    val fallbackPulseBaseline = remember(viewModel) { viewModel.fallbackTrigger.value }
    LaunchedEffect(fallbackTrigger) {
        if (!shouldPulse(fallbackTrigger, fallbackPulseBaseline)) return@LaunchedEffect
        repeat(3) {
            fallbackPulseAlpha.animateTo(1f, animationSpec = tween(350))
            fallbackPulseAlpha.animateTo(0f, animationSpec = tween(350))
        }
    }

    val pulseOverlay = fallbackPulseAlpha.value
    val pillBg = if (pulseOverlay > 0.01f) {
        lerp(
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.errorContainer,
            (0.75f * pulseOverlay).coerceIn(0f, 1f),
        )
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (ChatColors.isDark) 0.72f else 0.88f)
    }

    val thinkingLevel by viewModel.thinkingLevel.collectAsStateWithLifecycle()
    val fastBadgeEligible by viewModel.showFastModeToggle.collectAsStateWithLifecycle()
    val fastBadgeOn by viewModel.fastModeEnabled.collectAsStateWithLifecycle()

    val primaryLabel = modelName.ifBlank {
        selectedGroupName.ifBlank {
            if (selectedGroupId != null) {
                val defaultGroupId = providerRepository.defaultPrimaryGroupId
                availableGroups.firstOrNull { it.id == defaultGroupId }?.name
                    ?: stringResource(R.string.common_default)
            } else {
                ""
            }
        }
    }.ifBlank { stringResource(R.string.model_picker_no_model_selected) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .weight(1f, fill = false)
                .clip(CircleShape)
                .background(pillBg, CircleShape)
                .clickable(
                    interactionSource = modelPickerInteraction,
                    indication = ripple(),
                    onClick = onOpenModelPicker,
                )
                .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        ) {
            ModelVendorGlyph(
                modelId = modelId,
                modelDisplayName = modelName,
                providerType = providerType,
                size = 15.dp,
            )
            if (fastBadgeEligible && fastBadgeOn) {
                Icon(
                    Icons.Default.Bolt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                text = primaryLabel,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = noFontPad,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (selectedGroupId != null) {
                Icon(
                    Icons.Default.Layers,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    modifier = Modifier.size(12.dp),
                )
            }
            Icon(
                Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
        }

        if (viewModel.availableThinkingLevels.isNotEmpty() &&
            (thinkingLevel.isEnabled || viewModel.currentModelSupportsReasoning)
        ) {
            ThinkingLevelBadge(level = thinkingLevel, onClick = onOpenThinkingSheet)
        }
    }
}

@Composable
private fun ChatTopBarOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    isStreaming: Boolean,
    coroutineScope: CoroutineScope,
    viewModel: ChatViewModel,
    skillRepository: SkillRepository?,
    mcpRepository: MCPRepository?,
    memoryRepository: MemoryRepository?,
    onNewChat: () -> Unit,
    onOpenTerminal: () -> Unit,
    onBrowseChatFiles: () -> Unit,
    onEditSessionLoaded: (ChatSessionEntity?) -> Unit,
    onShowNewChatStopDialog: () -> Unit,
    onShowClearChatDialog: () -> Unit,
    onShowSkillsSheet: () -> Unit,
    onShowMcpsSheet: () -> Unit,
    onShowTokenUsageSheet: () -> Unit,
    onShowBackgroundSheet: () -> Unit,
    onShowEnhancedCacheDialog: () -> Unit,
) {
    MinisMenu(expanded = expanded, onDismissRequest = onDismiss) {
        val menuMemoryEnabled by viewModel.memoryEnabled.collectAsStateWithLifecycle()

        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_new_chat)) },
            onClick = {
                onDismiss()
                if (isStreaming) onShowNewChatStopDialog() else onNewChat()
            },
            leadingIcon = { MenuItemIcon(MinisIcons.SquareAndPencil) },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.sessionlist_edit_title_category)) },
            onClick = {
                onDismiss()
                coroutineScope.launch { onEditSessionLoaded(viewModel.loadSessionEntity()) }
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Edit) },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.appearance_chat_background)) },
            onClick = {
                onDismiss()
                onShowBackgroundSheet()
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Wallpaper) },
        )
        MinisMenuDivider()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_clear_chat), color = MaterialTheme.colorScheme.error) },
            onClick = {
                onDismiss()
                onShowClearChatDialog()
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Delete, tint = MaterialTheme.colorScheme.error) },
        )
        MinisMenuDivider()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_open_terminal)) },
            onClick = {
                onDismiss()
                onOpenTerminal()
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Terminal) },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_open_browser)) },
            onClick = {
                onDismiss()
                viewModel.toggleBrowserSheet()
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Language) },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_browse_chat_files)) },
            onClick = {
                onDismiss()
                onBrowseChatFiles()
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Folder) },
        )
        MinisMenuDivider()
        if (skillRepository != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.session_skills_title)) },
                onClick = {
                    onDismiss()
                    onShowSkillsSheet()
                },
                leadingIcon = { MenuItemIcon(Icons.Outlined.Extension) },
            )
        }
        if (mcpRepository != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.session_mcps_title)) },
                onClick = {
                    onDismiss()
                    onShowMcpsSheet()
                },
                leadingIcon = { MenuItemIcon(Icons.Outlined.Handyman) },
            )
        }
        if (memoryRepository != null && menuMemoryEnabled) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.session_memory_title)) },
                onClick = {
                    onDismiss()
                    viewModel.toggleMemorySheet()
                },
                leadingIcon = { MenuItemIcon(Icons.Outlined.Psychology) },
            )
        }
        MinisMenuDivider()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.settings_token_usage)) },
            onClick = {
                onDismiss()
                onShowTokenUsageSheet()
            },
            leadingIcon = { MenuItemIcon(Icons.Outlined.Tag) },
        )

        val showEnhancedCache by viewModel.showEnhancedCacheToggle.collectAsStateWithLifecycle()
        val enhancedCacheOn by viewModel.enhancedCacheEnabled.collectAsStateWithLifecycle()
        if (showEnhancedCache) {
            val toggleEnhancedCache = {
                if (enhancedCacheOn) {
                    viewModel.setEnhancedCacheEnabled(false)
                } else if (viewModel.isEnhancedCacheConfirmed()) {
                    viewModel.setEnhancedCacheEnabled(true)
                } else {
                    onDismiss()
                    onShowEnhancedCacheDialog()
                }
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_menu_enhanced_cache)) },
                onClick = toggleEnhancedCache,
                leadingIcon = { MenuItemIcon(Icons.Outlined.History) },
                trailingIcon = {
                    SettingsSwitch(checked = enhancedCacheOn, onCheckedChange = { toggleEnhancedCache() })
                },
            )
        }

        val showFastMode by viewModel.showFastModeToggle.collectAsStateWithLifecycle()
        val fastModeOn by viewModel.fastModeEnabled.collectAsStateWithLifecycle()
        if (showFastMode) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_menu_fast_mode)) },
                onClick = { viewModel.setFastModeEnabled(!fastModeOn) },
                leadingIcon = { MenuItemIcon(Icons.Outlined.Bolt) },
                trailingIcon = {
                    SettingsSwitch(checked = fastModeOn, onCheckedChange = { viewModel.setFastModeEnabled(it) })
                },
            )
        }

        val autoCompactOn by viewModel.autoCompactEnabled.collectAsStateWithLifecycle()
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_auto_compact)) },
            onClick = { viewModel.setAutoCompactEnabled(!autoCompactOn) },
            leadingIcon = { MenuItemIcon(Icons.Outlined.CloseFullscreen) },
            trailingIcon = {
                SettingsSwitch(checked = autoCompactOn, onCheckedChange = { viewModel.setAutoCompactEnabled(it) })
            },
        )

        if (BuildConfig.DEBUG) {
            MinisMenuDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.debug_trigger_crash_menu), color = MaterialTheme.colorScheme.error) },
                onClick = {
                    onDismiss()
                    throw RuntimeException("Debug crash triggered by user (T287)")
                },
                leadingIcon = { MenuItemIcon(Icons.Outlined.BugReport, tint = MaterialTheme.colorScheme.error) },
            )
        }
    }
}
