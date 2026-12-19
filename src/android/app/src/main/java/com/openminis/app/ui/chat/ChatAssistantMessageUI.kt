package com.openminis.app.ui.chat

// [T-android-split-chat] Assistant-message + tool-pill + thinking rendering
// extracted verbatim from ChatScreen.kt: AssistantHeader, AssistantMessageView,
// BoundsTrackedBlock, InlineErrorBanner, ToolStopButton,
// formatToolDetailsForClipboard, ToolCallPill, ThinkingBlock.
// Full import block copied (unused=warnings); externally-called ones internal.

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.KeyboardArrowDown
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CloseFullscreen
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.DropdownMenuItem
import com.openminis.app.BuildConfig
import com.openminis.app.R
import com.openminis.app.ui.settings.autoExpandThinkingEnabled
import com.openminis.app.ui.components.MinisMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3Api
import com.openminis.app.ui.theme.MaterialShapes
import com.openminis.app.ui.theme.ExpressiveLoadingIndicator
import com.openminis.app.ui.theme.toShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.input.key.key
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.ui.theme.ChatColors
import com.openminis.app.ui.components.rememberDecorativeTick
import com.openminis.app.ui.components.decorativePhase
import androidx.compose.ui.draw.drawWithCache

private val AssistantSparkleGradient by lazy {
    Brush.linearGradient(colors = listOf(SparkleColor1, SparkleColor2))
}

private val usageClockFormatter = ThreadLocal.withInitial {
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
}

@Composable
internal fun AssistantHeader(
    modelId: String? = null,
    modelDisplayName: String? = null,
    providerType: String? = null,
    fallbackModelId: String? = null,
    fallbackModelName: String? = null,
    fallbackProviderType: String? = null,
) {
    val effectiveModelId = modelId?.takeIf { it.isNotBlank() }
        ?: fallbackModelId?.takeIf { it.isNotBlank() }
    val effectiveProviderType = providerType?.takeIf { it.isNotBlank() }
        ?: fallbackProviderType?.takeIf { it.isNotBlank() }
    val displayName = modelDisplayName?.takeIf { it.isNotBlank() }
        ?: fallbackModelName?.takeIf { it.isNotBlank() }
        ?: effectiveModelId?.substringAfterLast('/')
        ?: stringResource(R.string.chat_assistant_fallback_name)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = 14.dp, bottom = 6.dp),
    ) {
        ModelVendorAvatar(
            modelId = effectiveModelId,
            modelDisplayName = displayName,
            providerType = effectiveProviderType,
            size = 26.dp,
            iconSize = 15.dp,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = displayName,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.5.sp,
                lineHeight = 20.sp,
                letterSpacing = (-0.1).sp,
            ),
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Action toolbar + compact generation speed / context caption placed directly
 * beneath every completed assistant reply.
 */
@Composable
internal fun AssistantMessageFooter(
    copyText: String,
    tokenUsage: ChatTokenUsage?,
    isStreaming: Boolean,
    canRegenerate: Boolean,
    onCopyMarkdown: () -> Unit,
    onCopyPlainText: () -> Unit,
    onRegenerate: () -> Unit,
    onSpeak: () -> Unit,
    onShare: () -> Unit,
    onQuoteToInput: () -> Unit,
    onCompactAbove: (() -> Unit)?,
    onDeleteFromHere: (() -> Unit)?,
    onToggleUsageDetails: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var copiedFeedback by remember { mutableStateOf(false) }
    var moreExpanded by remember { mutableStateOf(false) }
    val actionInk = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
    val disabledInk = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.32f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.offset(x = (-6).dp),
        ) {
            // 1. Copy Markdown
            FooterActionIconButton(
                enabled = copyText.isNotBlank(),
                contentDescription = stringResource(R.string.common_copy),
                onClick = {
                    onCopyMarkdown()
                    copiedFeedback = true
                    scope.launch {
                        kotlinx.coroutines.delay(1_600L)
                        copiedFeedback = false
                    }
                },
            ) {
                Icon(
                    imageVector = if (copiedFeedback) Icons.Default.Check else Icons.Outlined.ContentCopy,
                    contentDescription = stringResource(R.string.common_copy),
                    tint = when {
                        copiedFeedback -> MaterialTheme.colorScheme.primary
                        copyText.isNotBlank() -> actionInk
                        else -> disabledInk
                    },
                    modifier = Modifier.size(18.dp),
                )
            }

            // 2. Regenerate reply
            FooterActionIconButton(
                enabled = !isStreaming && canRegenerate,
                contentDescription = stringResource(R.string.chat_footer_regenerate),
                onClick = onRegenerate,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = stringResource(R.string.chat_footer_regenerate),
                    tint = if (!isStreaming && canRegenerate) actionInk else disabledInk,
                    modifier = Modifier.size(19.dp),
                )
            }

            // 3. Read aloud (TTS)
            FooterActionIconButton(
                enabled = copyText.isNotBlank(),
                contentDescription = stringResource(R.string.read_aloud_group),
                onClick = onSpeak,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
                    contentDescription = stringResource(R.string.read_aloud_group),
                    tint = if (copyText.isNotBlank()) actionInk else disabledInk,
                    modifier = Modifier.size(19.dp),
                )
            }

            // 4. Share reply
            FooterActionIconButton(
                enabled = copyText.isNotBlank(),
                contentDescription = stringResource(R.string.common_share),
                onClick = onShare,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Share,
                    contentDescription = stringResource(R.string.common_share),
                    tint = if (copyText.isNotBlank()) actionInk else disabledInk,
                    modifier = Modifier.size(18.dp),
                )
            }

            // 5. Overflow actions
            Box {
                FooterActionIconButton(
                    enabled = true,
                    contentDescription = stringResource(R.string.chat_footer_more),
                    onClick = { moreExpanded = true },
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.chat_footer_more),
                        tint = actionInk,
                        modifier = Modifier.size(18.dp),
                    )
                }
                MinisMenu(
                    expanded = moreExpanded,
                    onDismissRequest = { moreExpanded = false },
                ) {
                    if (copyText.isNotBlank()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_footer_copy_plain)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.Description,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                moreExpanded = false
                                onCopyPlainText()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_footer_quote)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.FormatQuote,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                moreExpanded = false
                                onQuoteToInput()
                            },
                        )
                    }
                    if (onCompactAbove != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_footer_compact_above)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.CloseFullscreen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                moreExpanded = false
                                onCompactAbove()
                            },
                        )
                    }
                    if (onDeleteFromHere != null) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(R.string.chat_longpress_delete_from_here),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                moreExpanded = false
                                onDeleteFromHere()
                            },
                        )
                    }
                }
            }
        }

        // Subtle generation metrics line (e.g. "⚡ 107.1 tok/s   📚 343 上下文")
        if (tokenUsage != null) {
            val tps = tokenUsage.tokensPerSecond
            val ctx = tokenUsage.latestContextTokens
            val outTokens = tokenUsage.outputTokens
            val metaInk = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f)
            if (tps != null || ctx > 0 || outTokens > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onToggleUsageDetails)
                        .padding(vertical = 2.dp),
                ) {
                    if (tps != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Bolt,
                                contentDescription = null,
                                tint = metaInk,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = String.format(java.util.Locale.US, "%.1f tok/s", tps),
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                color = metaInk,
                                maxLines = 1,
                            )
                        }
                    }
                    if (ctx > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Layers,
                                contentDescription = null,
                                tint = metaInk,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = "${formatTokenCount(ctx)} ${stringResource(R.string.chat_footer_context)}",
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                color = metaInk,
                                maxLines = 1,
                            )
                        }
                    } else if (tps == null && outTokens > 0) {
                        Text(
                            text = "${formatTokenCount(outTokens)} tokens",
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            color = metaInk,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FooterActionIconButton(
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/**
 * [T-android-usage-capsule-time] Token usage for a finished assistant turn,
 * plus the wall-clock time it finished — "ctx:57k in:2 out:408 cache:57k 22:30".
 *
 * Port of iOS `usageCapsule` / `usageSummary` (ChatMessageViews.swift:688,718):
 * same field order, same k-abbreviation, same rule that ctx / cache /
 * +cache appear only when non-zero. The time is the Android-side addition and
 * is appended last, in the same monospaced style, so the line reads as one
 * unit rather than a separate badge.
 *
 * Renders nothing without usage, which also covers a still-streaming turn and
 * any user message.
 */
@Composable
internal fun UsageCapsule(usage: ChatTokenUsage?, completedAt: Long?) {
    if (usage == null) return
    // Counts only. The time is a separate Text so it can be pushed to the far
    // edge; concatenating it made the whole line read as one run of digits.
    val summary = remember(usage) {
        buildString {
            if (usage.latestContextTokens > 0) append("ctx:${formatTokenCount(usage.latestContextTokens)} ")
            append("in:${formatTokenCount(usage.inputTokens)}")
            append(" out:${formatTokenCount(usage.outputTokens)}")
            if (usage.cacheReadTokens > 0) append(" cache:${formatTokenCount(usage.cacheReadTokens)}")
            if (usage.cacheCreationTokens > 0) append(" +cache:${formatTokenCount(usage.cacheCreationTokens)}")
        }
    }
    // 24-hour HH:mm, no seconds. Locale.US pins the pattern's digits while the
    // DEFAULT time zone keeps it the user's local clock — a locale-formatted
    // time could render 12-hour with AM/PM.
    val clock = remember(completedAt) {
        completedAt?.let {
            usageClockFormatter.get()!!.format(java.util.Date(it))
        }
    }
    val ink = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .padding(top = 4.dp, bottom = 4.dp)
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                    alpha = if (ChatColors.isDark) 0.56f else 0.78f,
                ),
                CircleShape,
            )
            .clip(CircleShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        // iOS uses the `speedometer` SF Symbol; Speed is the same idea in
        // Material's set.
        Icon(
            Icons.Default.Speed,
            contentDescription = null,
            tint = ink,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = summary,
            fontSize = 10.sp,
            lineHeight = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = ink,
            maxLines = 1,
        )
        clock?.let {
            // Pushed to the trailing edge so the finish time reads as its own
            // fact rather than another number in the counts.
            Spacer(Modifier.width(8.dp))
            Text(
                text = it,
                fontSize = 10.sp,
                lineHeight = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = ink,
                maxLines = 1,
            )
        }
    }
}

/**
 * 1234 -> "1.2k", 57000 -> "57k". Mirrors iOS `formatTokenCount`: a whole
 * multiple of 1000 drops the decimal, anything else keeps one place.
 */
private fun formatTokenCount(count: Int): String {
    if (count < 1000) return count.toString()
    val k = count / 1000.0
    return if (k % 1.0 == 0.0) "${k.toInt()}k" else String.format(java.util.Locale.US, "%.1fk", k)
}

@Composable
internal fun AssistantMessageView(
    message: ChatMessage,
    onRetry: (() -> Unit)? = null,
    // [T-android-usage-capsule-style] Whether this message's usage capsule is
    // currently revealed. Owned by the ViewModel so the flat renderer — which
    // emits the capsule as a separate list item — can share the same state.
    revealed: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        AssistantHeader(
            modelId = message.modelId,
            modelDisplayName = message.modelDisplayName,
            providerType = message.providerType,
        )

        // Render blocks in original order — text, thinking, and tool calls interleaved
        // exactly as they arrived in the stream (each assistant turn may contain multiple
        // text ↔ tool_use transitions, which must be preserved for coherent reading).
        val toolPillBlocks = message.toolBlocks.filter { it.kind == "tool_use" }
        val lastThinkingId = message.toolBlocks.lastOrNull { it.kind == "thinking" }?.id
        // [T-android-thinking-auto-collapse] Mirror the FlatChatItem path's
        // `isLastBlockOverall` so the legacy renderer's ThinkingBlock also
        // flips !isStreaming when a sibling block arrives (id of the last
        // block of ANY kind in the message). See ChatFlatItems builder.
        val lastBlockIdOverall = message.toolBlocks.lastOrNull()?.id
        // Backward compat: if there are no text blocks but message.content is non-empty
        // (e.g. legacy sessions saved before the text-block migration), fall back to
        // rendering message.content after all tool blocks.
        val hasAnyTextBlock = message.toolBlocks.any { it.kind == "text" }
        val lastTextBlockIndex = message.toolBlocks.indexOfLast { it.kind == "text" }
        message.toolBlocks.forEachIndexed { index, block ->
            when (block.kind) {
                "thinking" -> {
                    // T300: same per-message thinking-level gate as the
                    // FlatChatItem path. AssistantMessageView is currently
                    // unreferenced (legacy pre-FlatChatItem code) but the
                    // gate stays here so any future re-introduction
                    // doesn't silently bring back the always-render bug.
                    val effectiveLevel = message.thinkingLevel
                        ?: com.openminis.app.data.model.ThinkingLevel.MEDIUM
                    if (effectiveLevel.isEnabled) {
                        // [T-android-thinking-auto-collapse] Stream signal
                        // requires THIS block to be the trailing block of
                        // any kind, not just the last thinking — see
                        // FlatChatItem path + iOS ThinkingBlockView parity.
                        val isTrailingThinking = block.id == lastBlockIdOverall
                        ThinkingBlock(
                            block,
                            isStreaming = isTrailingThinking && message.isStreaming,
                            isLast = block.id == lastThinkingId,
                        )
                    }
                }
                "info" -> {
                    FallbackInfoBlock(block)
                }
                "text" -> {
                    if (block.content.isNotEmpty()) {
                        val isLastTextBlock = index == lastTextBlockIndex
                        val streaming = message.isStreaming && isLastTextBlock
                        // T-android-gc-storm-issue17: defensive guard on the legacy
                        // pre-FlatChatItem path too.
                        LargeContentGuard(
                            content = block.content,
                            isStreaming = streaming,
                            stableKey = "legacy-text:${message.id}:${block.id}",
                        ) {
                            StreamingMarkdownText(
                                content = block.content,
                                // Only the trailing text block is "still streaming"; earlier
                                // text blocks (before a tool call) are frozen.
                                isStreaming = streaming,
                            )
                        }
                    }
                }
                else -> {
                    // tool_use
                    ToolCallPill(block, allToolBlocks = toolPillBlocks)
                }
            }
        }

        // Typing indicator when streaming with no content yet (info-only blocks don't count)
        val hasRealBlocks = message.toolBlocks.any { it.kind != "info" }
        if (message.isStreaming && message.content.isEmpty() && !hasRealBlocks) {
            TypingIndicator()
        }

        // Legacy fallback: render message.content when no text blocks exist (old sessions).
        if (!hasAnyTextBlock && message.content.isNotEmpty()) {
            LargeContentGuard(
                content = message.content,
                isStreaming = message.isStreaming,
                stableKey = "legacy-fallback:${message.id}",
            ) {
                StreamingMarkdownText(
                    content = message.content,
                    isStreaming = message.isStreaming,
                )
            }
        }

        // Inline error banner (iOS: red exclamation + error text + Retry button)
        if (message.error != null) {
            InlineErrorBanner(error = message.error, onRetry = onRetry)
        }

        // [T-android-usage-capsule-time] Last line of the turn, after the error
        // banner: the usage belongs to the run as a whole, including a run that
        // ended badly.
        // Same !isStreaming gate the flat path applies, so both renderers
        // reveal the capsule at the same moment.
        //
        // [T-android-usage-capsule-style] Revealed only while the user has
        // toggled this message on. The tap that sets it lives in the flat
        // renderer, which is the path that actually runs; this legacy view
        // honours the same state so a future revival cannot regress to the
        // always-visible footer.
        AnimatedVisibility(
            visible = !message.isStreaming && revealed,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            UsageCapsule(message.tokenUsage, message.completedAt)
        }
    }
}

/**
 * Wraps a per-message LazyColumn item, registering its bounds (in window
 * coordinates) into [LocalMessageBoundsRegistry] so the selection toolbar
 * can look up which message a selection rect belongs to. The slot key
 * disambiguates multiple items belonging to the same message id (e.g. a
 * message with several text blocks).
 */
@Composable
internal fun BoundsTrackedBlock(
    messageId: String,
    slotKey: String,
    markdown: String,
    content: @Composable () -> Unit,
) {
    val registry = LocalMessageBoundsRegistry.current
    Box(
        modifier = Modifier.onGloballyPositioned { coords ->
            registry?.put(messageId, slotKey, coords.boundsInWindow(), markdown)
        },
    ) {
        content()
    }
    androidx.compose.runtime.DisposableEffect(messageId, slotKey) {
        onDispose { registry?.remove(messageId, slotKey) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun InlineErrorBanner(error: String, onRetry: (() -> Unit)? = null) {
    val clipboard = LocalClipboardManager.current
    val errContainer = MaterialTheme.colorScheme.errorContainer
    val onErrContainer = MaterialTheme.colorScheme.onErrorContainer
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(errContainer)
            .combinedClickable(
                onClick = {},
                onLongClick = {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(error))
                },
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Error,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = error,
            color = onErrContainer,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onRetry != null) {
            Spacer(modifier = Modifier.width(10.dp))
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error)
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onError,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    stringResource(R.string.chat_longpress_retry),
                    color = MaterialTheme.colorScheme.onError,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ToolStopButton(
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.stop_tool)
    Box(
        modifier = modifier.size(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .requiredSize(26.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.errorContainer)
                .clickable(
                    onClickLabel = label,
                    onClick = onStop,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(RoundedCornerShape(2.5.dp))
                    .background(MaterialTheme.colorScheme.error),
            )
        }
    }
}

// ─── Tool Call Capsule (iOS: Capsule(), inline, tool-colored icon + title + duration) ─

/**
 * [T-android-tool-bubble-longpress-menu] Render a tool_use block as a
 * human-readable, paste-back-friendly clipboard string: the tool call
 * (name + id + pretty-printed input JSON) followed by the tool result
 * (char count + status + the result text). Input JSON is pretty-printed
 * when it parses as a JSON object/array; otherwise it's emitted verbatim
 * so a malformed / partial args string still copies usefully.
 */
internal fun formatToolDetailsForClipboard(block: AssistantBlock): String {
    val prettyInput = run {
        val raw = block.toolArgs
        if (raw.isBlank()) return@run "(none)"
        try {
            when (raw.trimStart().firstOrNull()) {
                '{' -> org.json.JSONObject(raw).toString(2)
                '[' -> org.json.JSONArray(raw).toString(2)
                else -> raw
            }
        } catch (_: Exception) {
            raw
        }
    }
    val statusLabel = when (block.toolStatus) {
        ToolBlockStatus.SUCCESS -> "success"
        ToolBlockStatus.FAILED -> "error"
        ToolBlockStatus.TIMEOUT -> "timeout"
        ToolBlockStatus.CANCELLED -> "cancelled"
        ToolBlockStatus.RUNNING, ToolBlockStatus.STREAMING, ToolBlockStatus.PENDING -> "running"
        null -> "unknown"
    }
    val resultText = block.content
    return buildString {
        append("## Tool Call\n")
        append("name: ").append(block.toolName).append('\n')
        append("id: ").append(block.id).append('\n')
        append("input:\n").append(prettyInput).append('\n')
        append('\n')
        append("## Tool Result\n")
        append("(").append(resultText.length).append(" chars, ").append(statusLabel).append(")\n")
        if (resultText.isNotEmpty()) append(resultText)
    }
}
/**
 * [T-android-decorative-anim-perf] One full left-to-right shimmer sweep.
 * Stepping happens on the shared decorative clock (~30 fps); see
 * DecorativeAnimation.kt for why a 2.8 s decorative sweep does not earn the
 * panel's full refresh rate.
 */
private const val SHIMMER_PERIOD_MS = 2800


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolCallPill(
    block: AssistantBlock,
    allToolBlocks: List<AssistantBlock> = listOf(block),
    onRetry: (() -> Unit)? = null,
    onStop: (() -> Unit)? = null,
    onOpenTerminalWithCommand: (String) -> Unit = {},
    // T261: detail open routes through ChatViewModel so the sheet survives
    // LazyColumn item disposal. Default no-op for the legacy
    // AssistantMessageView call site (currently dead code).
    onOpenDetail: (String) -> Unit = {},
    // [T-android-tool-bubble-longpress-menu] Long-press actions. Null
    // disables the corresponding menu item (e.g. re-run is null while
    // streaming or when there's no preceding user turn to re-run from).
    onRerunFromHere: (() -> Unit)? = null,
    onCopyDetails: (() -> Unit)? = null,
) {
    if (com.openminis.app.BuildConfig.DEBUG && false) {
        android.util.Log.d("ToolChain[UI]", "ToolCallPill render: id=${block.id} name=${block.toolName} title=${block.toolTitle} status=${block.toolStatus} contentLen=${block.content.length} argsLen=${block.toolArgs.length}")
    }

    val isRunning = block.toolStatus == ToolBlockStatus.RUNNING ||
        block.toolStatus == ToolBlockStatus.STREAMING ||
        block.toolStatus == ToolBlockStatus.PENDING
    val isDone = block.toolStatus == ToolBlockStatus.SUCCESS
    val isFailed = block.toolStatus == ToolBlockStatus.FAILED ||
        block.toolStatus == ToolBlockStatus.TIMEOUT
    val isCancelled = block.toolStatus == ToolBlockStatus.CANCELLED

    val toolAccent = expressiveToolAccent(block.toolName)
    val controlSummary = helperControlSummary(block).takeIf {
        com.openminis.app.agent.jobs.HelperRunner.isSubAgentToolName(block.toolName)
    }
    val toolIcon = if (controlSummary != null) Icons.Default.Tune else toolIconFor(block.toolName)

    val iconTint = when {
        isFailed -> MaterialTheme.colorScheme.error
        isCancelled -> MaterialTheme.colorScheme.outline
        else -> toolAccent
    }

    val displayIcon = toolIcon

    val shimmerTick = if (isRunning) rememberDecorativeTick() else null
    var showToolMenu by remember { mutableStateOf(false) }

    val pillShape = RoundedCornerShape(18.dp)
    val pillBg = when {
        isFailed -> MaterialTheme.colorScheme.errorContainer.copy(alpha = if (ChatColors.isDark) 0.45f else 0.72f)
        isRunning -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = if (ChatColors.isDark) 0.52f else 0.78f)
        else -> com.openminis.app.ui.theme.expressiveCardColor()
    }
    val badgeShape = if (isRunning) {
        MaterialShapes.Sunny.toShape()
    } else {
        CircleShape
    }

    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
      Box(modifier = Modifier.weight(1f, fill = false)) {
        Row(
            modifier = Modifier
                .background(pillBg, pillShape)
                .clip(pillShape)
                .combinedClickable(
                    onClick = { onOpenDetail(block.id) },
                    onLongClick = if (onRerunFromHere != null || onCopyDetails != null) {
                        { showToolMenu = true }
                    } else null,
                )
                .padding(start = 7.dp, end = 12.dp)
                .height(38.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .background(
                        iconTint.copy(alpha = if (ChatColors.isDark) 0.22f else 0.13f),
                        badgeShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    displayIcon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(14.dp),
                )
            }

            Spacer(modifier = Modifier.width(9.dp))

            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = controlSummary ?: block.toolTitle.ifEmpty { block.toolName },
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isRunning) {
                    StreamingDotsText()
                }
            }

            if (!isRunning) {
                val (statusIcon, statusTint) = when {
                    isFailed -> Icons.Default.Error to MaterialTheme.colorScheme.error
                    isCancelled -> Icons.Default.Cancel to MaterialTheme.colorScheme.outline
                    isDone -> Icons.Default.CheckCircle to MaterialTheme.colorScheme.primary
                    else -> Icons.Default.CheckCircle to MaterialTheme.colorScheme.primary
                }
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = statusIcon,
                    contentDescription = null,
                    tint = statusTint,
                    modifier = Modifier.size(15.dp),
                )
            }
            if (isRunning && onStop != null) {
                Spacer(modifier = Modifier.width(8.dp))
                ToolStopButton(onStop = onStop)
            }
        }
        if (shimmerTick != null) {
            val shimmerColor = MaterialTheme.colorScheme.primary
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(pillShape)
                    .graphicsLayer {
                        val phase = decorativePhase(shimmerTick.value, SHIMMER_PERIOD_MS)
                        translationX = (-1f + phase * 3f) * size.width
                    }
                    .drawWithCache {
                        val band = size.width * 0.6f
                        val brush = Brush.linearGradient(
                            colors = listOf(
                                shimmerColor.copy(alpha = 0f),
                                shimmerColor.copy(alpha = 0.16f),
                                shimmerColor.copy(alpha = 0f),
                            ),
                            start = Offset(0f, 0f),
                            end = Offset(band, 0f),
                        )
                        onDrawBehind {
                            drawRect(brush = brush, size = androidx.compose.ui.geometry.Size(band, size.height))
                        }
                    },
            )
        }
        val toolMenuWidthDp = minOf(220, LocalConfiguration.current.screenWidthDp).dp
        MinisMenu(
            expanded = showToolMenu,
            onDismissRequest = { showToolMenu = false },
            offset = androidx.compose.ui.unit.DpOffset(0.dp, 6.dp),
            modifier = Modifier.widthIn(max = toolMenuWidthDp),
            minWidth = toolMenuWidthDp,
        ) {
            if (onRerunFromHere != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.tool_longpress_rerun_from_here)) },
                    onClick = { showToolMenu = false; onRerunFromHere() },
                    leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
            if (onCopyDetails != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.tool_longpress_copy_details)) },
                    onClick = { showToolMenu = false; onCopyDetails() },
                    leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }
      }
    }
}

// iOS-style bouncing dots (3 dots, easeInOut, staggered delay)
// [T-android-split-chat] BouncingDots / StreamingDotsText / TypingIndicator
// moved verbatim to ChatIndicators.kt (same package, now `internal`).

// ─── Thinking Block (Material 3 Expressive Chain-of-Thought Card) ────────────

/**
 * [T-android-thinking-collapse-latch] Should a thinking block collapse itself
 * now that streaming has ended?
 *
 * Extracted from [ThinkingBlock] so the rule is testable: the composable needs
 * a live composition, but this is the whole user-visible behaviour — "it folds
 * itself away when the model stops thinking, unless you deliberately held it
 * open."
 *
 * @param isStreaming whether THIS block is still the streaming trailing block.
 * @param userIntent the user's last explicit toggle on this block: true =
 *   they expanded it, false = they collapsed it, null = never touched.
 */
internal fun shouldAutoCollapseThinking(isStreaming: Boolean, userIntent: Boolean?): Boolean {
    if (isStreaming) return false
    // An explicit collapse is already collapsed; re-collapsing is a no-op, but
    // returning false keeps the intent explicit. Everything else — untouched,
    // or expanded-while-streaming — folds away at stream end.
    return userIntent != false
}

@Composable
internal fun ThinkingBlock(block: AssistantBlock, isStreaming: Boolean, isLast: Boolean = true) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()
    val autoExpandThinking = remember { autoExpandThinkingEnabled(context) }
    var expanded by remember(block.id) { mutableStateOf(autoExpandThinking && isLast && isStreaming) }
    var userIntent by remember(block.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(block.id, isStreaming) {
        // One-shot auto-collapse when streaming for this block ends.
        if (shouldAutoCollapseThinking(isStreaming, userIntent)) expanded = false
    }
    val activeStreaming = isStreaming && block.toolStatus != ToolBlockStatus.SUCCESS
    val thinkingAccent = MaterialTheme.colorScheme.primary
    val charCount = block.content.length
    val thinkingWindowSize = 8000
    val thinkingHardCap = 100_000
    val overHardCap = charCount > thinkingHardCap
    var showFullContent by remember(block.id) { mutableStateOf(false) }
    var copiedThought by remember(block.id) { mutableStateOf(false) }
    if (copiedThought) {
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(1500)
            copiedThought = false
        }
    }

    val cardShape = RoundedCornerShape(if (expanded) 24.dp else 18.dp)
    val cardBg = if (activeStreaming) {
        MaterialTheme.colorScheme.primaryContainer.copy(
            alpha = if (ChatColors.isDark) 0.30f else 0.42f,
        )
    } else {
        com.openminis.app.ui.theme.expressiveCardColor()
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "thinkingChevron",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(cardShape)
            .background(cardBg),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (!overHardCap) userIntent = !expanded
                    if (overHardCap) showFullContent = true
                    else expanded = !expanded
                }
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .background(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = if (activeStreaming) MaterialShapes.Sunny.toShape()
                        else MaterialShapes.SoftBurst.toShape(),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (activeStreaming) {
                    ExpressiveLoadingIndicator(
                        color = thinkingAccent,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Psychology,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = stringResource(
                    if (activeStreaming) R.string.thinking_header_streaming
                    else R.string.thinking_header_done,
                ),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (activeStreaming) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            if (activeStreaming) {
                StreamingDotsText()
            }
            Spacer(modifier = Modifier.weight(1f))
            if ((expanded || overHardCap) && charCount > 0) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable {
                            clipboard.setText(AnnotatedString(block.content))
                            copiedThought = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (copiedThought) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = "Copy thought",
                        tint = if (copiedThought) thinkingAccent else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                        modifier = Modifier.size(16.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable { showFullContent = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.OpenInFull,
                        contentDescription = stringResource(R.string.thinking_view_full),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
            }
            if (overHardCap) {
                Text(
                    text = stringResource(R.string.thinking_view_full),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = thinkingAccent,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(17.dp)
                            .graphicsLayer { rotationZ = chevronRotation },
                    )
                }
            }
        }

        // Collapsed live thought snippet while streaming
        if (!expanded && activeStreaming && charCount > 0) {
            val liveSnippet = remember(block.content) { extractLiveThoughtSnippet(block.content) }
            if (liveSnippet.isNotEmpty()) {
                Text(
                    text = liveSnippet,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.84f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 54.dp, end = 16.dp, bottom = 11.dp),
                )
            }
        }

        AnimatedVisibility(visible = expanded && !overHardCap) {
            val scrollState = rememberScrollState()
            val isTruncated = charCount > thinkingWindowSize
            val displayContent = remember(block.content) {
                if (isTruncated) {
                    val full = block.content
                    val start = charCount - thinkingWindowSize
                    val nl = full.indexOf('\n', start)
                    if (nl in start until start + 200) full.substring(nl + 1)
                    else full.substring(start)
                } else {
                    block.content
                }
            }
            var userScrolledAway by remember(block.id) { mutableStateOf(false) }
            LaunchedEffect(scrollState, block.id) {
                snapshotFlow {
                    Triple(
                        scrollState.value,
                        scrollState.maxValue,
                        scrollState.isScrollInProgress,
                    )
                }.collect { (v, max, dragging) ->
                    val gap = (max - v).coerceAtLeast(0)
                    when {
                        dragging && gap > 4 -> userScrolledAway = true
                        gap <= 4 -> userScrolledAway = false
                    }
                }
            }
            LaunchedEffect(scrollState, block.id, isStreaming) {
                if (!isStreaming) return@LaunchedEffect
                snapshotFlow { scrollState.maxValue }
                    .collect {
                        if (userScrolledAway) return@collect
                        scrollState.scrollTo(scrollState.maxValue)
                    }
            }

            val segments = remember(displayContent) { parseThoughtSegments(displayContent) }
            val canScrollUp = scrollState.canScrollBackward
            val canScrollDown = scrollState.canScrollForward

            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                )
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .then(
                                if (canScrollUp || canScrollDown) {
                                    Modifier
                                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                        .drawWithCache {
                                            val h = size.height
                                            val fadeBrush = if (h > 1f) {
                                                val topFade = (16.dp.toPx() / h).coerceIn(0.01f, 0.16f)
                                                val bottomFade = (1f - (18.dp.toPx() / h).coerceIn(0.01f, 0.16f))
                                                val stops = buildList {
                                                    if (canScrollUp) {
                                                        add(0f to Color.Transparent)
                                                        add(topFade to Color.Black)
                                                    } else {
                                                        add(0f to Color.Black)
                                                    }
                                                    if (canScrollDown) {
                                                        add(bottomFade to Color.Black)
                                                        add(1f to Color.Transparent)
                                                    } else {
                                                        add(1f to Color.Black)
                                                    }
                                                }.toTypedArray()
                                                Brush.verticalGradient(colorStops = stops)
                                            } else {
                                                null
                                            }
                                            onDrawWithContent {
                                                drawContent()
                                                if (fadeBrush != null) {
                                                    drawRect(
                                                        brush = fadeBrush,
                                                        blendMode = BlendMode.DstIn,
                                                    )
                                                }
                                            }
                                        }
                                } else Modifier,
                            )
                            .verticalScroll(scrollState)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        if (isTruncated) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 10.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .clickable { showFullContent = true }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.thinking_view_full),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = thinkingAccent,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = Icons.Default.OpenInFull,
                                    contentDescription = null,
                                    tint = thinkingAccent,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        ThoughtTimelineContent(
                            segments = segments,
                            activeStreaming = activeStreaming,
                            wellBackground = cardBg,
                        )
                    }

                    if (userScrolledAway && canScrollDown) {
                        Surface(
                            onClick = {
                                userScrolledAway = false
                                coroutineScope.launch {
                                    scrollState.animateScrollTo(scrollState.maxValue)
                                }
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shadowElevation = 2.dp,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(12.dp)
                                .size(30.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = "Scroll to latest thought",
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showFullContent) {
            ThinkingFullContentDialog(
                content = block.content,
                onDismiss = { showFullContent = false },
            )
        }
    }
}

private sealed class ThoughtSegment {
    data class Heading(val title: String) : ThoughtSegment()
    data class Paragraph(val text: String) : ThoughtSegment()
    data class Bullet(val marker: String, val text: String) : ThoughtSegment()
    data class Quote(val text: String) : ThoughtSegment()
    data class Code(val lang: String, val code: String) : ThoughtSegment()
}

private val THOUGHT_HEADING_REGEX = Regex("""^\s*#{1,4}\s+(.+?)\s*$""")
private val THOUGHT_BOLD_TITLE_REGEX = Regex("""^\s*\*\*([^*]{2,90})\*\*:?\s*$""")
private val THOUGHT_BULLET_REGEX = Regex("""^\s*([-*•]|\d+[.)])\s+(.+)$""")
private val THOUGHT_SNIPPET_HEADING_PREFIX_REGEX = Regex("""^#{1,4}\s+""")
private val THOUGHT_SNIPPET_BULLET_PREFIX_REGEX = Regex("""^([-*•]|\d+[.)]|>)\s+""")

private fun extractLiveThoughtSnippet(raw: String): String {
    if (raw.isBlank()) return ""
    val start = (raw.length - 420).coerceAtLeast(0)
    val tail = raw.substring(start)
    val lines = tail.split('\n')
    for (i in lines.indices.reversed()) {
        val trimmed = lines[i].trim()
        if (trimmed.isEmpty() || trimmed.startsWith("```")) continue
        return trimmed
            .replace(THOUGHT_SNIPPET_HEADING_PREFIX_REGEX, "")
            .replace(THOUGHT_SNIPPET_BULLET_PREFIX_REGEX, "")
            .replace("**", "")
            .replace("__", "")
            .replace("`", "")
            .trim()
    }
    return ""
}

private fun parseThoughtSegments(raw: String): List<ThoughtSegment> {
    if (raw.isBlank()) return emptyList()
    val result = ArrayList<ThoughtSegment>()
    val lines = raw.split('\n')
    val paraBuf = StringBuilder()
    var inFence = false
    var fenceLang = ""
    val codeBuf = StringBuilder()

    fun flushParagraph() {
        if (paraBuf.isNotEmpty()) {
            val text = paraBuf.toString().trim()
            if (text.isNotEmpty()) {
                result.add(ThoughtSegment.Paragraph(text))
            }
            paraBuf.setLength(0)
        }
    }

    for (line in lines) {
        val trimmedStart = line.trimStart()
        if (trimmedStart.startsWith("```")) {
            if (inFence) {
                result.add(ThoughtSegment.Code(fenceLang, codeBuf.toString().trimEnd()))
                codeBuf.setLength(0)
                fenceLang = ""
                inFence = false
            } else {
                flushParagraph()
                inFence = true
                fenceLang = trimmedStart.removePrefix("```").trim()
            }
            continue
        }
        if (inFence) {
            if (codeBuf.isNotEmpty()) codeBuf.append('\n')
            codeBuf.append(line)
            continue
        }
        if (trimmedStart.isEmpty()) {
            flushParagraph()
            continue
        }
        val headingMatch = THOUGHT_HEADING_REGEX.matchEntire(line)
            ?: THOUGHT_BOLD_TITLE_REGEX.matchEntire(line)
        if (headingMatch != null) {
            flushParagraph()
            result.add(ThoughtSegment.Heading(headingMatch.groupValues[1].trim()))
            continue
        }
        if (trimmedStart.startsWith(">")) {
            flushParagraph()
            val quoteText = trimmedStart.removePrefix(">").trimStart()
            if (quoteText.isNotEmpty()) {
                result.add(ThoughtSegment.Quote(quoteText))
            }
            continue
        }
        val bulletMatch = THOUGHT_BULLET_REGEX.matchEntire(line)
        if (bulletMatch != null) {
            flushParagraph()
            val rawMarker = bulletMatch.groupValues[1]
            val cleanMarker = if (rawMarker == "-" || rawMarker == "*") "•" else rawMarker
            result.add(ThoughtSegment.Bullet(cleanMarker, bulletMatch.groupValues[2].trim()))
            continue
        }
        if (paraBuf.isNotEmpty()) paraBuf.append(' ')
        paraBuf.append(trimmedStart)
    }
    if (inFence && codeBuf.isNotEmpty()) {
        result.add(ThoughtSegment.Code(fenceLang, codeBuf.toString().trimEnd()))
    }
    flushParagraph()
    return result
}

private fun formatThoughtInline(
    text: String,
    boldColor: Color,
    codeColor: Color,
    codeBg: Color,
): AnnotatedString {
    if (!text.contains('*') && !text.contains('`')) {
        return AnnotatedString(text)
    }
    return buildAnnotatedString {
        var i = 0
        val n = text.length
        while (i < n) {
            when {
                text.startsWith("**", i) -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 2) {
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor)) {
                            append(text.substring(i + 2, end))
                        }
                        i = end + 2
                    } else {
                        append(text[i])
                        i++
                    }
                }
                text[i] == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i + 1) {
                        withStyle(
                            SpanStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                                color = codeColor,
                                background = codeBg,
                            ),
                        ) {
                            append("\u2006" + text.substring(i + 1, end) + "\u2006")
                        }
                        i = end + 1
                    } else {
                        append('`')
                        i++
                    }
                }
                text[i] == '*' && (i + 1 < n && text[i + 1] != ' ') -> {
                    val end = text.indexOf('*', i + 1)
                    if (end > i + 1 && end - i <= 120) {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            append(text.substring(i + 1, end))
                        }
                        i = end + 1
                    } else {
                        append('*')
                        i++
                    }
                }
                else -> {
                    append(text[i])
                    i++
                }
            }
        }
    }
}

@Composable
private fun ThoughtTimelineContent(
    segments: List<ThoughtSegment>,
    activeStreaming: Boolean,
    wellBackground: Color,
) {
    if (segments.isEmpty()) return
    val primaryColor = MaterialTheme.colorScheme.primary
    val railColor = primaryColor.copy(alpha = if (ChatColors.isDark) 0.28f else 0.18f)
    val headingColor = MaterialTheme.colorScheme.onSurface
    val bodyColor = MaterialTheme.colorScheme.onSurfaceVariant
    val inlineCodeColor = MaterialTheme.colorScheme.onSecondaryContainer
    val inlineCodeBg = MaterialTheme.colorScheme.secondaryContainer.copy(
        alpha = if (ChatColors.isDark) 0.45f else 0.52f,
    )
    val codeCardBg = MaterialTheme.colorScheme.surfaceContainer
    val hasHeadings = remember(segments) { segments.any { it is ThoughtSegment.Heading } }
    val lastHeadingIndex = remember(segments) {
        segments.indexOfLast { it is ThoughtSegment.Heading }
    }
    val contentStartIndent = if (hasHeadings) 18.dp else 0.dp

    Column(
        verticalArrangement = Arrangement.spacedBy(7.dp),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (hasHeadings) {
                    Modifier.drawBehind {
                        val x = 4.dp.toPx()
                        val stroke = 2.dp.toPx()
                        if (size.height > 16.dp.toPx()) {
                            drawLine(
                                color = railColor,
                                start = Offset(x, 10.dp.toPx()),
                                end = Offset(x, size.height - 6.dp.toPx()),
                                strokeWidth = stroke,
                                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                            )
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        segments.forEachIndexed { index, segment ->
            when (segment) {
                is ThoughtSegment.Heading -> {
                    val isTrailingStep = activeStreaming && index == lastHeadingIndex
                    val dotColor = if (isTrailingStep) primaryColor else primaryColor.copy(alpha = 0.78f)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = if (index == 0) 0.dp else 8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .background(wellBackground, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(if (isTrailingStep) 7.dp else 6.dp)
                                    .background(dotColor, CircleShape),
                            )
                        }
                        Spacer(modifier = Modifier.width(9.dp))
                        Text(
                            text = formatThoughtInline(
                                text = segment.title,
                                boldColor = headingColor,
                                codeColor = inlineCodeColor,
                                codeBg = inlineCodeBg,
                            ),
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontSize = 13.5.sp,
                                lineHeight = 19.sp,
                            ),
                            fontWeight = FontWeight.SemiBold,
                            color = headingColor,
                        )
                    }
                }

                is ThoughtSegment.Paragraph -> {
                    Text(
                        text = formatThoughtInline(
                            text = segment.text,
                            boldColor = headingColor,
                            codeColor = inlineCodeColor,
                            codeBg = inlineCodeBg,
                        ),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.5.sp,
                            lineHeight = 20.5.sp,
                        ),
                        color = bodyColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = contentStartIndent),
                    )
                }

                is ThoughtSegment.Bullet -> {
                    Row(
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = contentStartIndent),
                    ) {
                        Text(
                            text = segment.marker,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = primaryColor.copy(alpha = 0.80f),
                            modifier = Modifier.widthIn(min = 14.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = formatThoughtInline(
                                text = segment.text,
                                boldColor = headingColor,
                                codeColor = inlineCodeColor,
                                codeBg = inlineCodeBg,
                            ),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 13.5.sp,
                                lineHeight = 20.sp,
                            ),
                            color = bodyColor,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is ThoughtSegment.Quote -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = contentStartIndent)
                            .drawBehind {
                                drawRoundRect(
                                    color = primaryColor.copy(alpha = 0.45f),
                                    topLeft = Offset.Zero,
                                    size = androidx.compose.ui.geometry.Size(2.5.dp.toPx(), size.height),
                                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
                                )
                            }
                            .padding(start = 10.dp, top = 2.dp, bottom = 2.dp),
                    ) {
                        Text(
                            text = formatThoughtInline(
                                text = segment.text,
                                boldColor = headingColor,
                                codeColor = inlineCodeColor,
                                codeBg = inlineCodeBg,
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                fontStyle = FontStyle.Italic,
                            ),
                            color = bodyColor.copy(alpha = 0.92f),
                        )
                    }
                }

                is ThoughtSegment.Code -> {
                    val hScroll = rememberScrollState()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = contentStartIndent, top = 2.dp, bottom = 2.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(codeCardBg)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (segment.lang.isNotEmpty()) {
                            Text(
                                text = segment.lang,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                color = primaryColor,
                                modifier = Modifier.padding(bottom = 5.dp),
                            )
                        }
                        Box(modifier = Modifier.horizontalScroll(hScroll)) {
                            Text(
                                text = segment.code,
                                fontSize = 12.sp,
                                lineHeight = 17.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = headingColor.copy(alpha = 0.92f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * [T-thinking-render-perf-android] Full-screen Chain-of-Thought reader.
 * Uses rich structured timeline formatting up to 32K chars and falls back
 * to native [android.widget.TextView] above 32K so 100K+ streams stay O(1).
 */
@Composable
private fun ThinkingFullContentDialog(content: String, onDismiss: () -> Unit) {
    val textColor = MaterialTheme.colorScheme.onSurface
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    if (copied) {
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(1500)
            copied = false
        }
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .background(MaterialTheme.colorScheme.primaryContainer, MaterialShapes.SoftBurst.toShape()),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Psychology,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.thinking_header_done),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        onClick = {
                            clipboard.setText(AnnotatedString(content))
                            copied = true
                        },
                        shape = CircleShape,
                        color = com.openminis.app.ui.theme.expressiveChromeColor(),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                                contentDescription = "Copy",
                                tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        onClick = onDismiss,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(android.R.string.ok),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                }
                if (content.length <= 32_000) {
                    val fullSegments = remember(content) { parseThoughtSegments(content) }
                    val dialogScroll = rememberScrollState()
                    val cardBg = com.openminis.app.ui.theme.expressiveCardColor()
                    SelectionContainer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(dialogScroll)
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                                .padding(bottom = 20.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(cardBg)
                                    .padding(18.dp),
                            ) {
                                ThoughtTimelineContent(
                                    segments = fullSegments,
                                    activeStreaming = false,
                                    wellBackground = cardBg,
                                )
                            }
                        }
                    }
                } else {
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { ctx ->
                            android.widget.ScrollView(ctx).apply {
                                addView(
                                    android.widget.TextView(ctx).apply {
                                        textSize = 13.5f
                                        setTextColor(textColor.toArgb())
                                        setTextIsSelectable(true)
                                        setPadding(40, 24, 40, 64)
                                        text = content
                                    }
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    }
}
