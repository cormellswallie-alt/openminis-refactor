package com.openminis.app.ui.chat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.ui.theme.ChatColors

/**
 * Recognized AI model vendors mapped to official monochrome SVG vector drawables
 * (`res/drawable/ic_vendor_*.xml`) and tasteful light/dark brand inks.
 *
 * Resolution inspects the model id / display name FIRST so models served via
 * OpenAI-compatible relays or OpenRouter (e.g. `OpenAI · DeepSeek V3`,
 * `OpenRouter · anthropic/claude-sonnet-4`) still show their true vendor emblem.
 */
internal enum class ModelVendor(
    @DrawableRes val iconRes: Int,
    val lightInk: Color,
    val darkInk: Color,
) {
    DEEPSEEK(R.drawable.ic_vendor_deepseek, Color(0xFF3E63DD), Color(0xFF8AA8FF)),
    ANTHROPIC(R.drawable.ic_vendor_anthropic, Color(0xFFC86442), Color(0xFFE89A7C)),
    OPENAI(R.drawable.ic_vendor_openai, Color.Unspecified, Color.Unspecified),
    GEMINI(R.drawable.ic_vendor_gemini, Color(0xFF3B78E7), Color(0xFF8AB4F8)),
    XAI(R.drawable.ic_vendor_xai, Color.Unspecified, Color.Unspecified),
    QWEN(R.drawable.ic_vendor_qwen, Color(0xFF5B53E6), Color(0xFFA29BFF)),
    KIMI(R.drawable.ic_vendor_kimi, Color.Unspecified, Color.Unspecified),
    ZHIPU(R.drawable.ic_vendor_zhipu, Color(0xFF3655F5), Color(0xFF849BFF)),
    META(R.drawable.ic_vendor_meta, Color(0xFF0A66D6), Color(0xFF70B0FF)),
    MISTRAL(R.drawable.ic_vendor_mistral, Color(0xFFD95A16), Color(0xFFFF9859)),
    MINIMAX(R.drawable.ic_vendor_minimax, Color(0xFFD93B65), Color(0xFFFF82A3)),
    DOUBAO(R.drawable.ic_vendor_doubao, Color(0xFF2B6BF2), Color(0xFF7FA9FF)),
    OPENROUTER(R.drawable.ic_vendor_openrouter, Color(0xFF5D5FEF), Color(0xFFA0A3FF)),
    COPILOT(R.drawable.ic_vendor_copilot, Color.Unspecified, Color.Unspecified),
    GENERIC(R.drawable.ic_vendor_generic, Color.Unspecified, Color.Unspecified),
}

internal fun resolveModelVendor(
    modelId: String?,
    modelDisplayName: String?,
    providerType: String?,
): ModelVendor {
    val combined = buildString {
        if (!modelId.isNullOrBlank()) append(modelId.lowercase()).append(' ')
        if (!modelDisplayName.isNullOrBlank()) append(modelDisplayName.lowercase())
    }

    if (combined.isNotBlank()) {
        when {
            combined.contains("deepseek") -> return ModelVendor.DEEPSEEK
            combined.contains("claude") || combined.contains("anthropic") -> return ModelVendor.ANTHROPIC
            combined.contains("gemini") || combined.contains("gemma") || combined.contains("imagen") ->
                return ModelVendor.GEMINI
            combined.contains("grok") || combined.contains("xai/") || combined.contains("x-ai/") ->
                return ModelVendor.XAI
            combined.contains("qwen") || combined.contains("qwq") || combined.contains("qvq") ||
                combined.contains("tongyi") -> return ModelVendor.QWEN
            combined.contains("kimi") || combined.contains("moonshot") -> return ModelVendor.KIMI
            combined.contains("glm") || combined.contains("zhipu") || combined.contains("chatglm") ->
                return ModelVendor.ZHIPU
            combined.contains("llama") || combined.contains("meta-") || combined.contains("meta/") ->
                return ModelVendor.META
            combined.contains("mistral") || combined.contains("mixtral") ||
                combined.contains("codestral") || combined.contains("pixtral") ||
                combined.contains("devstral") -> return ModelVendor.MISTRAL
            combined.contains("minimax") || combined.contains("abab") -> return ModelVendor.MINIMAX
            combined.contains("doubao") || combined.contains("bytedance") ||
                combined.contains("seed-") || combined.contains("skylark") -> return ModelVendor.DOUBAO
            combined.contains("copilot") -> return ModelVendor.COPILOT
            combined.contains("gpt") || combined.contains("chatgpt") ||
                combined.contains("openai") || combined.contains("codex") ||
                OPENAI_REASONING_REGEX.containsMatchIn(combined) -> return ModelVendor.OPENAI
        }
    }

    val p = providerType?.lowercase()?.trim().orEmpty()
    return when {
        p.contains("anthropic") || p.contains("claude") -> ModelVendor.ANTHROPIC
        p.contains("gemini") || p.contains("google") -> ModelVendor.GEMINI
        p.contains("deepseek") -> ModelVendor.DEEPSEEK
        p.contains("xai") || p.contains("grok") -> ModelVendor.XAI
        p.contains("kimi") || p.contains("moonshot") -> ModelVendor.KIMI
        p.contains("copilot") -> ModelVendor.COPILOT
        p.contains("openrouter") -> ModelVendor.OPENROUTER
        p.contains("openai") -> ModelVendor.OPENAI
        else -> ModelVendor.GENERIC
    }
}

private val OPENAI_REASONING_REGEX = Regex("""(?:^|[\s/_-])o[134](?:$|[\s/_-]|mini|pro|preview)""")

@Composable
internal fun ModelVendor.resolvedInk(): Color {
    val brand = if (ChatColors.isDark) darkInk else lightInk
    return when {
        brand.isSpecified -> brand
        this == ModelVendor.GENERIC -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
}

/**
 * Circular tonal badge displaying the model vendor's official SVG mark, used
 * as the assistant message avatar in place of the Minis app logo.
 */
@Composable
internal fun ModelVendorAvatar(
    modelId: String?,
    modelDisplayName: String?,
    providerType: String?,
    modifier: Modifier = Modifier,
    size: Dp = 26.dp,
    iconSize: Dp = 15.dp,
) {
    val vendor = resolveModelVendor(modelId, modelDisplayName, providerType)
    val ink = vendor.resolvedInk()
    val brandSpecified = (if (ChatColors.isDark) vendor.darkInk else vendor.lightInk).isSpecified
    val containerColor = if (brandSpecified) {
        ink.copy(alpha = if (ChatColors.isDark) 0.16f else 0.11f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(vendor.iconRes),
            contentDescription = null,
            tint = ink,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Bare vendor SVG glyph for compact inline pills (e.g. composer model switcher).
 */
@Composable
internal fun ModelVendorGlyph(
    modelId: String?,
    modelDisplayName: String?,
    providerType: String?,
    modifier: Modifier = Modifier,
    size: Dp = 15.dp,
    tintOverride: Color? = null,
) {
    val vendor = resolveModelVendor(modelId, modelDisplayName, providerType)
    val ink = tintOverride ?: vendor.resolvedInk()
    Icon(
        painter = painterResource(vendor.iconRes),
        contentDescription = null,
        tint = ink,
        modifier = modifier.size(size),
    )
}
