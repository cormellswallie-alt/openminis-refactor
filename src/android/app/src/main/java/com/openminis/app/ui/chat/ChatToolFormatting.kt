package com.openminis.app.ui.chat

import com.openminis.app.R

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.ChecklistRtl
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private val stepTimeZone = TimeZone.getDefault()
private val stepTimestampFormatter = ThreadLocal.withInitial {
    SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = stepTimeZone }
}

internal fun formatStepTimestamp(epochMs: Long): String =
    stepTimestampFormatter.get()!!.format(epochMs)

internal fun formatStepDuration(seconds: Long, stillRunning: Boolean): String {
    val safe = seconds.coerceAtLeast(0L)
    val base = when {
        safe < 60L -> "${safe}s"
        safe < 3600L -> {
            val m = safe / 60L
            val s = safe % 60L
            if (s == 0L) "${m}m" else "${m}m${s}s"
        }
        else -> {
            val h = safe / 3600L
            val m = (safe % 3600L) / 60L
            if (m == 0L) "${h}h" else "${h}h${m}m"
        }
    }
    return if (stillRunning) "$base…" else base
}

// Theme-harmonized M3 Expressive tool accents (adapts to Material You dynamic color)
@Composable
internal fun expressiveToolAccent(toolName: String): Color = when (toolName) {
    "shell_execute", "file_write", "file_edit" -> MaterialTheme.colorScheme.primary
    "memory_write", "memory_get", "ask_user", "update_steps",
    "subagent_task", "delegate_task", "agent_status" -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.secondary
}

// Static fallback accents for non-composable notification/int callers
internal fun toolAccentColor(toolName: String): Color = when (toolName) {
    "shell_execute" -> Color(0xFF10B981)
    "file_read" -> Color(0xFF0EA5E9)
    "file_search" -> Color(0xFF06B6D4)
    "repo_map" -> Color(0xFF0284C7)
    "file_write" -> Color(0xFF4F46E5)
    "file_edit" -> Color(0xFFF59E0B)
    "browser_use" -> Color(0xFF3B82F6)
    "read_image" -> Color(0xFF9333EA)
    "memory_write", "memory_get" -> Color(0xFFEC4899)
    "web_search" -> Color(0xFF06B6D4)
    "ask_user" -> Color(0xFF6366F1)
    "update_steps" -> Color(0xFF0D9488)
    "finish_goal" -> Color(0xFF059669)
    "packet_capture" -> Color(0xFF0891B2)
    "subagent_task", "delegate_task", "agent_status" -> HelperAccentStatic
    else -> Color(0xFF64748B)
}

internal fun toolIconFor(toolName: String) = when (toolName) {
    "shell_execute" -> Icons.Default.Terminal
    "file_read" -> Icons.Default.Description
    "file_search" -> Icons.Default.Search
    "repo_map" -> Icons.Default.Search
    "file_write" -> Icons.AutoMirrored.Filled.NoteAdd
    "file_edit" -> Icons.Default.EditNote
    "browser_use" -> Icons.Default.Language
    "read_image" -> Icons.Default.Image
    "memory_write", "memory_get" -> Icons.Default.Psychology
    "web_search" -> Icons.Default.Search
    "ask_user" -> Icons.Outlined.ChecklistRtl
    "update_steps" -> Icons.Outlined.ChecklistRtl
    "finish_goal" -> Icons.Default.Flag
    "packet_capture" -> Icons.Outlined.Radar
    "subagent_task", "delegate_task", "agent_status" -> Icons.Default.Groups
    else -> Icons.Default.Build
}

@androidx.annotation.DrawableRes
internal fun toolIconResFor(toolName: String?): Int = when (toolName) {
    "shell_execute" -> R.drawable.ic_tool_terminal
    "file_read" -> R.drawable.ic_tool_description
    "file_search" -> R.drawable.ic_tool_search
    "repo_map" -> R.drawable.ic_tool_search
    "file_write" -> R.drawable.ic_tool_note_add
    "file_edit" -> R.drawable.ic_tool_edit_note
    "browser_use" -> R.drawable.ic_tool_globe
    "read_image" -> R.drawable.ic_tool_image
    "memory_write", "memory_get" -> R.drawable.ic_tool_psychology
    "web_search" -> R.drawable.ic_tool_search
    "ask_user" -> R.drawable.ic_tool_questionnaire
    "update_steps" -> R.drawable.ic_tool_questionnaire
    "finish_goal" -> R.drawable.ic_tool_questionnaire
    "packet_capture" -> R.drawable.ic_tool_packet_capture
    "subagent_task", "delegate_task", "agent_status" -> R.drawable.ic_tool_groups
    else -> R.drawable.ic_tool_build
}

@androidx.annotation.ColorInt
internal fun toolAccentColorInt(toolName: String?): Int = when (toolName) {
    "subagent_task", "delegate_task", "agent_status" -> 0xFF8B5CF6.toInt()
    else -> toolAccentColor(toolName.orEmpty()).toArgb()
}

internal fun friendlyToolTitleFor(toolName: String?): String =
    if (toolName.isNullOrEmpty()) "Minis" else ChatPayloadCodec.friendlyToolTitle(toolName)

internal fun toolDisplayName(toolName: String): String = when (toolName) {
    "shell_execute" -> "terminal"
    "file_read" -> "file reader"
    "file_search" -> "file search"
    "repo_map" -> "repo map"
    "file_write" -> "file writer"
    "file_edit" -> "file editor"
    "browser_use" -> "browser"
    "read_image" -> "image viewer"
    "memory_write" -> "memory"
    "memory_get" -> "memory"
    "web_search" -> "search"
    "ask_user" -> "questionnaire"
    "update_steps" -> "task checklist"
    "finish_goal" -> "goal"
    "packet_capture" -> "packet capture"
    "subagent_task", "delegate_task", "agent_status" -> "agent"
    else -> toolName
}

internal fun toolTitleLabel(toolName: String): String = when (toolName) {
    "shell_execute" -> "Minis is using Shell"
    "file_read" -> "Minis is reading File"
    "file_search" -> "Minis is searching Files"
    "repo_map" -> "Minis is mapping Repo"
    "file_write" -> "Minis is using Editor"
    "file_edit" -> "Minis is editing File"
    "browser_use" -> "Minis is using Browser"
    "read_image" -> "Minis is reading Image"
    "memory_write", "memory_get" -> "Minis is using Memory"
    "web_search" -> "Minis is using Search"
    "ask_user" -> "Minis is asking Questions"
    "update_steps" -> "Minis is updating Steps"
    "finish_goal" -> "Minis is completing Goal"
    "packet_capture" -> "Minis is capturing Traffic"
    "subagent_task", "delegate_task", "agent_status" -> "Minis is using an Agent"
    else -> "Minis is using ${toolDisplayName(toolName)}"
}

internal fun formatToolDuration(ms: Long): String {
    val seconds = ms / 1000.0
    return when {
        seconds < 1 -> String.format("%.1fs", seconds)
        seconds < 60 -> String.format("%.0fs", seconds)
        else -> {
            val m = (seconds / 60).toInt()
            val s = (seconds % 60).toInt()
            "${m}m ${s}s"
        }
    }
}
