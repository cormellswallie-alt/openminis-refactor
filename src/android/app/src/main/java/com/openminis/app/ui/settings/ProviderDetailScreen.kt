package com.openminis.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MovieCreation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.components.MinisAlertDialog
import com.openminis.app.ui.util.bringIntoViewOnFocus
import com.openminis.app.R
import kotlinx.coroutines.launch
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.MinisOutlinedButton
import com.openminis.app.ui.components.MinisSmallButton
import com.openminis.app.ui.components.MinisSmallOutlinedButton
import com.openminis.app.ui.components.MinisSmallTextButton
import com.openminis.app.ui.components.SectionTextField

private const val TAG = "ProviderDetail"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProviderDetailScreen(
    instanceId: String,
    providerRepository: ProviderRepository,
    onBack: () -> Unit,
    onModelEntryClick: (String) -> Unit = {},
    onAddCustomModel: () -> Unit = {},
    onVoiceServiceClick: (String) -> Unit = {},
) {
    val config by providerRepository.config.collectAsStateWithLifecycle()
    val instance = config.instances.find { it.id == instanceId }
    var showDeleteDialog by remember { mutableStateOf(false) }
    // T143: long-press → confirm delete on a single model entry. Built-in
    // entries (entry.isCustom == false) skip the gesture because the repo
    // re-creates them from ProviderType.builtInModels on next refresh anyway —
    // mirrors DebugProviderMutationMethods note "Built-in entries can't be
    // deleted — set isHidden=true instead".
    var entryToDelete by remember { mutableStateOf<com.openminis.app.data.model.ModelEntry?>(null) }
    // [T-android-model-row-hide-action] Id of the entry whose long-press menu is
    // open. Keyed by id rather than holding the ModelEntry so the menu re-reads
    // the CURRENT entry after a hide toggle — holding a stale copy would leave
    // the item labelled "Hide" right after hiding it.
    var menuEntryId by remember { mutableStateOf<String?>(null) }
    var deleted by remember(instanceId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (instance == null && !deleted) {
        LaunchedEffect(instanceId) { onBack() }
        return
    }
    if (instance == null) return

    var label by remember(instanceId) { mutableStateOf(instance.label) }
    val labelChanged = label.trim() != instance.label && label.isNotBlank()

    // [T-android-provider-apikey-save-stale] Hold the stored API key in Compose
    // state, NOT as a plain val that re-reads EncryptedSharedPreferences on every
    // recomposition. saveApiKey() writes with .apply() (async); a recomposition
    // right after Save (isEditingKey=false) would re-read prefs before the write
    // flushed and show the OLD key, making Save look like a no-op. Keeping it in
    // remember + updating it synchronously in onSave reflects the just-saved
    // value immediately, independent of the async flush.
    // [T-android-copilot-not-connected] An OAuth credential does not have to
    // live in the API-key store, so `loadApiKey` alone cannot answer for it.
    //
    // Every other OAuth provider here mirrors its token into that store on
    // login (Kimi, Claude, OpenAI, xAI, OpenRouter all call `saveApiKey`), which
    // is why reading it works for them. Copilot deliberately does not: its
    // credential is the two-tier GitHub/session pair under its own keys, and the
    // API-key path is excluded for it on purpose (T-android-copilot-oauth-only).
    // The result was a sign-in that fully succeeded — device flow complete,
    // session token minted, 28 models loaded — and a detail screen that still
    // said "Not connected", because it was asking the one store the credential
    // is never written to.
    //
    // Asked of the OAuth manager instead, which is what iOS does
    // (`CopilotOAuthManager.shared.isAuthenticated(instanceId:)` in
    // ProviderInstancesView). The placeholder below only has to be non-empty —
    // it drives the connected dot and the Sign In/Sign Out branch; the masked
    // display is meaningless for a credential the user never types, and showing
    // a masked GitHub token here would leak it into a screenshot for no reason.
    val detailContext = androidx.compose.ui.platform.LocalContext.current
    // Ask the same question the provider LIST already asks
    // (`OAuthManager.isAuthenticated()`), so the two screens cannot disagree —
    // and so a provider storing its credential elsewhere is handled by its own
    // manager rather than by a special case here.
    val oauthConnected = instance.credentialType == com.openminis.app.data.model.ProviderCredential.oauth &&
        com.openminis.app.auth.OAuthManager.forInstance(detailContext, instance)
            ?.isAuthenticated() == true
    var storedKey by remember(instanceId) {
        mutableStateOf(
            providerRepository.loadApiKey(instanceId)
                ?: if (oauthConnected) OAUTH_CONNECTED_PLACEHOLDER else "",
        )
    }
    var isEditingKey by remember(instanceId) { mutableStateOf(false) }
    var editKeyValue by remember(instanceId) { mutableStateOf("") }
    var keyVisible by remember(instanceId) { mutableStateOf(false) }

    var isEnabled by remember(instanceId) { mutableStateOf(instance.isEnabled) }
    var customBaseURL by remember(instanceId) { mutableStateOf(instance.customBaseURL ?: "") }
    var appendV1Suffix by remember(instanceId) { mutableStateOf(instance.appendV1Suffix) }
    // [T-provider-custom-user-agent] Per-provider UA override input. Only the
    // OpenAI-/Anthropic-compat custom-base section surfaces it (see gate below).
    var customUserAgent by remember(instanceId) { mutableStateOf(instance.customUserAgent ?: "") }

    val entries = providerRepository.entriesFor(instanceId)
    var isRefreshing by remember(instanceId) { mutableStateOf(false) }
    var refreshError by remember(instanceId) { mutableStateOf<String?>(null) }
    // [T-codex-dynamic-discovery GH#319] Set when the Codex discovery endpoint
    // rejects the stored credential. Shown as a dialog rather than silently
    // leaving the old list on screen, which would read as a successful refresh
    // while the account is signed out.
    var refreshAuthError by remember(instanceId) { mutableStateOf(false) }

    val exportContext = androidx.compose.ui.platform.LocalContext.current

    SettingsScaffold(
        title = instance.label,
        onBack = onBack,
        actions = {
            IconButton(
    shapes = androidx.compose.material3.IconButtonDefaults.shapes(),onClick = {
                AppLogger.info(TAG, "Export instance ${instance.id} (${instance.label})")
                exportProviderInstance(exportContext, providerRepository, instance)
            }) {
                Icon(Icons.Default.IosShare, contentDescription = stringResource(R.string.provider_detail_export))
            }
        },
    ) {
        // ─── Label ──────────────────────────────────────────────────
        SettingsSection(header = stringResource(R.string.provider_detail_label)) {
            SettingsCardBlock {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionTextField(
                        value = label,
                        onValueChange = { label = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    if (labelChanged) {
                        Spacer(modifier = Modifier.width(8.dp))
                        MinisSmallButton(onClick = {
                            val trimmedLabel = label.trim()
                            if (trimmedLabel.isNotEmpty()) {
                                label = trimmedLabel
                                providerRepository.updateInstance(instance.copy(label = trimmedLabel))
                                AppLogger.info(TAG, "Updated label for ${instance.id}: '$trimmedLabel'")
                            }
                        }) {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                }
            }
        }

        // ─── Credential / API Key ───────────────────────────────────
        val isOAuthProvider =
            instance.credentialType == com.openminis.app.data.model.ProviderCredential.oauth
        SettingsSection(
            header = if (isOAuthProvider) stringResource(R.string.add_provider_credential) else stringResource(R.string.provider_list_api_key),
            footer = if (isOAuthProvider) {
                "OAuth tokens are stored securely in encrypted storage."
            } else {
                null
            },
        ) {
            SettingsCardBlock {
                if (isOAuthProvider) {
                    OAuthCredentialBlock(
                        instance = instance,
                        storedKey = storedKey,
                        providerRepository = providerRepository,
                    )
                } else {
                    ApiKeyCredentialBlock(
                        storedKey = storedKey,
                        keyVisible = keyVisible,
                        onToggleVisibility = { keyVisible = !keyVisible },
                        isEditing = isEditingKey,
                        editValue = editKeyValue,
                        onEditValueChange = { editKeyValue = it },
                        onBeginEdit = {
                            isEditingKey = true
                            editKeyValue = storedKey
                        },
                        onCancelEdit = {
                            isEditingKey = false
                            editKeyValue = ""
                            keyVisible = false
                        },
                        onSave = {
                            val trimmedKey = editKeyValue.trim()
                            if (trimmedKey.isNotEmpty()) {
                                providerRepository.saveApiKey(instanceId, trimmedKey)
                            } else if (instance.allowsEmptyAPIKey) {
                                providerRepository.deleteApiKey(instanceId)
                            }
                            providerRepository.invalidateModelCache(instanceId)
                            // [T-android-provider-apikey-save-stale] Reflect the
                            // just-saved value in UI state immediately rather than
                            // re-reading the async-written prefs on recomposition.
                            storedKey = trimmedKey
                            refreshError = null
                            AppLogger.info(TAG, "Saved API key for ${instance.id}")
                            isEditingKey = false
                            editKeyValue = ""
                            keyVisible = false
                        },
                        allowEmptySave = instance.allowsEmptyAPIKey,
                    )
                }
            }
        }

        // Manual Bearer Token (OAuth providers only — proxy override)
        //
        // [T-android-copilot-oauth-only] …except Copilot, whose factory branch
        // never looks this token up: it wires `oauthTokenProvider` straight to
        // the session-token minter. A token pasted here was stored, shown as
        // configured, and then ignored on every request — a dead end that looks
        // like a feature. Mirrors iOS ProviderInstanceDetailView.
        if (isOAuthProvider && instance.providerType != ProviderType.githubCopilot) {
            SettingsSection(
                header = stringResource(R.string.provider_detail_manual_bearer_token),
                footer = stringResource(R.string.provider_detail_use_a_static_bearer_token_instead_of_the) +
                    "Useful with custom proxy endpoints.",
            ) {
                SettingsCardBlock {
                    ManualBearerTokenSection(
                        instance = instance,
                        context = androidx.compose.ui.platform.LocalContext.current,
                        onTokenChanged = { providerRepository.invalidateModelCache(instance.id) },
                    )
                }
            }
        }

        // ─── Custom Base URL ────────────────────────────────────────
        if (instance.providerType != ProviderType.openRouter) {
            val baseUrlValidationError = com.openminis.app.data.model.ProviderBaseUrlNormalizer
                .validateInput(customBaseURL, azureMode = instance.azureMode)
            SettingsSection(header = stringResource(R.string.provider_detail_custom_api_base)) {
                // URL input row — tighter vertical padding to match T226's
                // SectionTextField height shrink (~-20%).
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    SectionTextField(
                        value = customBaseURL,
                        onValueChange = { customBaseURL = it },
                        singleLine = true,
                        placeholder = stringResource(R.string.provider_detail_https_api_example_placeholder),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    if (baseUrlValidationError != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = baseUrlValidationError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (instance.providerType != ProviderType.gemini) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                    // Auto-append /v1 switch row — inline Row with heightIn=44dp
                    // so the row matches the URL-input row above and the save
                    // action below. SettingsSwitchRow's intrinsic 12dp padding
                    // around the 32dp Switch over-reported the height (~60dp),
                    // breaking the three-row rhythm in the Custom API base card
                    // (T231). Hidden for Gemini (uses /v1beta native path).
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.provider_detail_auto_append_v1),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        SettingsSwitch(
                            checked = appendV1Suffix,
                            onCheckedChange = { appendV1Suffix = it },
                        )
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                )
                // [T-provider-custom-user-agent] Custom User-Agent input —
                // for OpenAI-/Anthropic-/Gemini-compat (relay) protocols. Some
                // gateways reject Minis' default UA and only allow official
                // clients. Blank → default UA.
                val showUserAgentField = instance.providerType == ProviderType.openAI ||
                    instance.providerType == ProviderType.openAIResponses ||
                    instance.providerType == ProviderType.anthropic ||
                    instance.providerType == ProviderType.gemini
                if (showUserAgentField) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            text = stringResource(R.string.provider_detail_custom_user_agent),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        SectionTextField(
                            value = customUserAgent,
                            onValueChange = { customUserAgent = it },
                            singleLine = true,
                            placeholder = stringResource(R.string.provider_detail_custom_user_agent_placeholder),
                            fieldModifier = Modifier.bringIntoViewOnFocus(),
                        )
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                }
                // Save action — TextButton presentation so it reads as a list
                // row rather than a floating filled button inside the card.
                MinisSmallTextButton(
                    onClick = {
                        val trimmedBase = com.openminis.app.data.model.ProviderBaseUrlNormalizer
                            .sanitizeInput(customBaseURL, azureMode = instance.azureMode)
                        val trimmedUa = customUserAgent.trim()
                        customBaseURL = trimmedBase
                        customUserAgent = trimmedUa
                        refreshError = null
                        providerRepository.updateInstance(
                            instance.copy(
                                customBaseURL = trimmedBase.ifEmpty { null },
                                appendV1Suffix = if (instance.providerType == ProviderType.gemini) false else appendV1Suffix,
                                customUserAgent = trimmedUa.ifEmpty { null },
                            )
                        )
                        providerRepository.invalidateModelCache(instance.id)
                        android.widget.Toast.makeText(
                            detailContext,
                            detailContext.getString(R.string.provider_detail_url_saved_toast),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                        AppLogger.info(
                            TAG,
                            "Saved base URL for ${instance.id}: " +
                                "url='${trimmedBase.ifEmpty { "<default>" }}', appendV1=$appendV1Suffix, " +
                                "ua='${trimmedUa.ifEmpty { "<default>" }}'",
                        )
                    },
                    enabled = baseUrlValidationError == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.provider_detail_save_url_settings))
                }
            }
        }

        // ─── API Format (OpenAI API-key only) ───────────────────────
        if (instance.providerType == ProviderType.openAI &&
            instance.credentialType != com.openminis.app.data.model.ProviderCredential.oauth
        ) {
            SettingsSection(
                header = stringResource(R.string.provider_detail_api_format),
                footer = if (instance.useResponsesAPI) {
                    stringResource(R.string.provider_detail_api_format_footer_responses)
                } else {
                    stringResource(R.string.provider_detail_api_format_footer_chat)
                },
            ) {
                SettingsCardBlock {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = !instance.useResponsesAPI,
                            onClick = {
                                if (instance.useResponsesAPI) {
                                    providerRepository.updateInstance(instance.copy(useResponsesAPI = false))
                                    providerRepository.invalidateModelCache(instance.id)
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        ) { Text(stringResource(R.string.provider_detail_chat_completions)) }
                        SegmentedButton(
                            selected = instance.useResponsesAPI,
                            onClick = {
                                if (!instance.useResponsesAPI) {
                                    providerRepository.updateInstance(instance.copy(useResponsesAPI = true))
                                    providerRepository.invalidateModelCache(instance.id)
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        ) { Text(stringResource(R.string.provider_detail_responses_api)) }
                    }
                }
            }
        }

        // ─── Azure OpenAI ───────────────────────────────────────────
        // [T-android-azure-openai] Orthogonal to the API Format picker above —
        // Azure changes only the auth header (api-key:) and URL style (the user
        // pastes the full Azure endpoint, incl. ?api-version, into Custom API
        // Base). OpenAI API-key instances only. Ports iOS azureModeSection.
        if (instance.supportsAzureMode) {
            SettingsSection(
                header = stringResource(R.string.provider_detail_azure_openai),
                footer = stringResource(R.string.provider_detail_azure_openai_footer),
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.provider_detail_azure_openai),
                    checked = instance.azureMode,
                    onCheckedChange = { on ->
                        providerRepository.updateInstance(instance.copy(azureMode = on))
                        providerRepository.invalidateModelCache(instance.id)
                        AppLogger.info(TAG, "Set azureMode=$on for ${instance.id}")
                    },
                    showDivider = false,
                )
            }
        }


        // ─── Image Generation Endpoint ──────────────────────────────
        // [T-android-image-endpoint-mode] OpenAI-compatible providers only.
        // Picks how minis-model-use routes image-output models:
        // auto-probe / forced Images API / forced Chat Completions. Mirrors
        // iOS ProviderInstanceDetailView.imageEndpointSection.
        if (instance.supportsImageEndpointSetting) {
            val mode = instance.imageEndpointMode
            SettingsSection(
                header = "Image Generation",
                footer = when (mode) {
                    com.openminis.app.data.model.ImageEndpointMode.auto ->
                        if (instance.imageEndpointResolved != null) {
                            val resolved = if (instance.imageEndpointResolved ==
                                com.openminis.app.data.model.ImageEndpointMode.imagesGenerations
                            ) "/v1/images/generations" else "/v1/chat/completions"
                            "Auto: tries /v1/images/generations first, falls back to /v1/chat/completions. Last successful endpoint: $resolved."
                        } else {
                            "Auto: tries /v1/images/generations first, falls back to /v1/chat/completions. Caches the working endpoint after the first call."
                        }
                    com.openminis.app.data.model.ImageEndpointMode.imagesGenerations ->
                        "Always use /v1/images/generations."
                    com.openminis.app.data.model.ImageEndpointMode.chatCompletions ->
                        "Always use /v1/chat/completions (multimodal output)."
                },
            ) {
                SettingsCardBlock {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = mode == com.openminis.app.data.model.ImageEndpointMode.auto,
                            onClick = {
                                if (mode != com.openminis.app.data.model.ImageEndpointMode.auto) {
                                    providerRepository.updateInstance(
                                        instance.copy(
                                            imageEndpointMode = com.openminis.app.data.model.ImageEndpointMode.auto,
                                        ),
                                    )
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 3),
                        ) { Text("Auto") }
                        SegmentedButton(
                            selected = mode == com.openminis.app.data.model.ImageEndpointMode.imagesGenerations,
                            onClick = {
                                if (mode != com.openminis.app.data.model.ImageEndpointMode.imagesGenerations) {
                                    providerRepository.updateInstance(
                                        instance.copy(
                                            imageEndpointMode = com.openminis.app.data.model.ImageEndpointMode.imagesGenerations,
                                            // User-forced mode supersedes any cached probe result.
                                            imageEndpointResolved = null,
                                        ),
                                    )
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 3),
                        ) { Text("Images API") }
                        SegmentedButton(
                            selected = mode == com.openminis.app.data.model.ImageEndpointMode.chatCompletions,
                            onClick = {
                                if (mode != com.openminis.app.data.model.ImageEndpointMode.chatCompletions) {
                                    providerRepository.updateInstance(
                                        instance.copy(
                                            imageEndpointMode = com.openminis.app.data.model.ImageEndpointMode.chatCompletions,
                                            imageEndpointResolved = null,
                                        ),
                                    )
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 2, count = 3),
                        ) { Text("Chat") }
                    }
                }
            }
        }

        // ─── Status ─────────────────────────────────────────────────
        SettingsSection(header = stringResource(R.string.provider_detail_status)) {
            SettingsSwitchRow(
                title = stringResource(R.string.provider_detail_enabled),
                checked = isEnabled,
                onCheckedChange = {
                    isEnabled = it
                    providerRepository.updateInstance(instance.copy(isEnabled = it))
                    AppLogger.info(TAG, "Set enabled=$it for ${instance.id}")
                },
                showDivider = false,
            )
        }

        // ─── Voice Service (dual visibility) ────────────────────────
        // [T-android-provider-voice] When this instance owns audio-modality
        // models, link to its shadow Voice Service detail — the only path back
        // to the "Show in Voice Services" toggle once the shadow row is hidden
        // (mirrors iOS ProviderInstanceDetailView's Voice Service link with a
        // "Hidden" badge).
        if (providerRepository.hasVoiceModels(instance.id)) {
            SettingsSection(header = null) {
                SettingsRow(
                    title = stringResource(R.string.voice_services_section),
                    onClick = { onVoiceServiceClick(instance.id) },
                    showDivider = false,
                    trailing = if (providerRepository.isVoiceShadowDisabled(instance.id)) {
                        {
                            Text(
                                text = stringResource(R.string.voice_service_hidden_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }

        // ─── Thinking Rules [T-android-thinking-rules-phase2 §3] ─────
        ThinkingRulesSection(instance = instance, providerRepository = providerRepository)

        // ─── Models ─────────────────────────────────────────────────
        SettingsSection(
            header = stringResource(R.string.provider_detail_models_count_header, entries.size),
        ) {
            // Refresh action sits as the first row, mirroring the iOS
            // tap-to-refresh affordance in the section header area.
            SettingsRow(
                title = if (isRefreshing) "Refreshing…" else "Refresh model list",
                subtitle = refreshError,
                onClick = if (isRefreshing) {
                    null
                } else {
                    {
                        // Persist pending URL / v1 / User-Agent edits first so Refresh uses what the user typed.
                        val urlErr = if (instance.providerType != ProviderType.openRouter) {
                            com.openminis.app.data.model.ProviderBaseUrlNormalizer
                                .validateInput(customBaseURL, azureMode = instance.azureMode)
                        } else null
                        if (urlErr != null) {
                            refreshError = urlErr
                        } else {
                            isRefreshing = true
                            refreshAuthError = false
                            refreshError = null
                            val trimmedBase = com.openminis.app.data.model.ProviderBaseUrlNormalizer
                                .sanitizeInput(customBaseURL, azureMode = instance.azureMode)
                            val trimmedUa = customUserAgent.trim()
                            val effectiveAppendV1 = if (instance.providerType == ProviderType.gemini) false else appendV1Suffix
                            val targetInstance = if (
                                instance.providerType != ProviderType.openRouter && (
                                    (instance.customBaseURL ?: "") != trimmedBase ||
                                        instance.appendV1Suffix != effectiveAppendV1 ||
                                        (instance.customUserAgent ?: "") != trimmedUa
                                    )
                            ) {
                                customBaseURL = trimmedBase
                                customUserAgent = trimmedUa
                                instance.copy(
                                    customBaseURL = trimmedBase.ifEmpty { null },
                                    appendV1Suffix = effectiveAppendV1,
                                    customUserAgent = trimmedUa.ifEmpty { null },
                                ).also {
                                    providerRepository.updateInstance(it)
                                    providerRepository.invalidateModelCache(it.id)
                                }
                            } else {
                                instance
                            }
                            scope.launch {
                                var vendorErr: String? = null
                                try {
                                    providerRepository.refreshModels(
                                        targetInstance,
                                        forceRefresh = true,
                                        onVendorError = { vendorErr = it },
                                    )
                                    refreshError = vendorErr
                                    AppLogger.info(TAG, "Refreshed models for ${targetInstance.id} (vendorErr=$vendorErr)")
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: com.openminis.app.data.repository.CodexDiscoveryAuthException) {
                                    AppLogger.warning(TAG, "Refresh rejected credential: ${e.message}")
                                    refreshAuthError = true
                                } catch (e: Exception) {
                                    AppLogger.warning(TAG, "Refresh models failed: ${e.message}")
                                    refreshError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                                } finally {
                                    isRefreshing = false
                                }
                            }
                        }
                    }
                },
                showChevron = false,
                trailing = {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.provider_detail_refresh_models),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                showDivider = entries.isNotEmpty() || true,
            )

            entries.forEachIndexed { idx, entry ->
                // Drive both tap and long-press from a Box wrapper so we
                // don't have to expand SettingsRow's signature.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        // [T-android-hidden-model-visual-state] Dim hidden
                        // entries so the list visually distinguishes them from
                        // active models — the " • Hidden" subtitle suffix alone
                        // wasn't enough for users to tell them apart. alpha is
                        // visual-only, so the row stays tappable to re-show the
                        // model from its detail screen.
                        .then(if (entry.isHidden) Modifier.alpha(0.45f) else Modifier)
                        .combinedClickable(
                            onClick = { onModelEntryClick(entry.id) },
                            // [T-android-model-row-hide-action] Long-press now
                            // opens a menu instead of going straight to delete.
                            // Hiding was previously reachable ONLY by opening
                            // the model's detail screen, flipping the
                            // Visibility switch and pressing Save — five steps
                            // for what iOS does with one tap on an eye button
                            // in this very list (ProviderInstanceDetailView).
                            //
                            // A menu rather than a trailing icon button because
                            // the row's trailing slot is a FIXED 72dp capability
                            // -badge area, deliberately sized so the chevron
                            // lands at the same x on every row; adding a button
                            // there would reintroduce the ragged column that
                            // sizing exists to prevent.
                            //
                            // It also fills a dead gesture: long-press used to
                            // be null for built-in entries, so they had no
                            // context action at all. They still cannot be
                            // deleted (the repo re-creates them from
                            // ProviderType.builtInModels on the next refresh),
                            // but hiding is exactly the supported way to get one
                            // out of the picker.
                            onLongClick = { menuEntryId = entry.id },
                        ),
                ) {
                    // [T-android-model-capability-output-tags]
                    // The list previously read INPUT modalities only, so a
                    // generator like gpt-image-2 (image_output) or an
                    // audio_output model showed no capability badge at all.
                    // Surface both directions — input badges are muted, output
                    // badges use a tinted "generate"-style glyph so they read
                    // distinctly. Mirrors iOS #669.
                    val inputModalities = entry.model.inputModalities.orEmpty()
                    val outputModalities = entry.model.outputModalities.orEmpty()
                    val hasBadge = inputModalities.any { it in modalityIconKeys } ||
                        outputModalities.any { it in modalityOutputIconKeys }
                    SettingsRow(
                        title = entry.model.displayName,
                        subtitle = buildString {
                            append(entry.model.id)
                            if (entry.isHidden) append(" • Hidden")
                        },
                        // onClick = null so SettingsRow doesn't add a second
                        // clickable that would swallow the long-press. The
                        // wrapping Box owns both gestures.
                        onClick = null,
                        showChevron = true,
                        showDivider = idx != entries.lastIndex,
                        // [T-android-settings-ui-md3] #8 two-line row (name + id)
                        // uses the MD3 double-line height (72dp).
                        minHeight = 72.dp,
                        // #9 The capability-icon area has a FIXED width so the
                        // trailing chevron lands at the same x on every row,
                        // regardless of how many badges (0–4) a model has —
                        // previously the chevron slid left/right per row and the
                        // column looked ragged. Icons right-align within the slot.
                        trailing = {
                            Box(
                                modifier = Modifier.width(72.dp),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                if (hasBadge) {
                                    ModalityIconsRow(inputModalities, outputModalities)
                                }
                            }
                        },
                    )

                    // [T-android-model-row-hide-action] Row context menu. Anchored
                    // inside the row's Box so it opens over the entry the user
                    // pressed. Delete stays custom-only, matching the previous
                    // long-press behaviour and the repo's constraint.
                    com.openminis.app.ui.components.MinisMenu(
                        expanded = menuEntryId == entry.id,
                        onDismissRequest = { menuEntryId = null },
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (entry.isHidden) R.string.provider_detail_show_model
                                        else R.string.provider_detail_hide_model,
                                    ),
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    if (entry.isHidden) Icons.Filled.Visibility
                                    else Icons.Filled.VisibilityOff,
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                menuEntryId = null
                                // Write straight through — no Save step. This is
                                // the whole point of the affordance, and it
                                // mirrors iOS, whose eye button calls
                                // store.updateEntry immediately.
                                providerRepository.updateEntry(entry.copy(isHidden = !entry.isHidden))
                                AppLogger.info(
                                    TAG,
                                    "Model entry ${entry.id} (${entry.model.displayName}) " +
                                        "isHidden ${entry.isHidden} -> ${!entry.isHidden}",
                                )
                            },
                        )
                        if (entry.isCustom) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(R.string.common_delete),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                },
                                onClick = {
                                    menuEntryId = null
                                    entryToDelete = entry
                                },
                            )
                        }
                    }
                }
            }
        }

        // Pure-action rows render as standalone buttons — no Section/Card wrap.
        // Match iOS visual: button sits on the page background with horizontal
        // gutter padding only. The 20dp top padding mirrors SettingsSection's
        // top spacing so the rhythm against the cards above stays consistent.
        MinisOutlinedButton(
            onClick = onAddCustomModel,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(top = 20.dp),
        ) {
            Text(stringResource(R.string.provider_detail_add_custom_model))
        }

        // [T-android-delete-provider-button-height] The "Delete provider" button
        // uses the same default 48dp MinisButtonHeight as "Add custom model"
        // above it for visual consistency (no explicit .height override). The
        // destructive intent is conveyed by the error container color, not by a
        // taller button.
        MinisButton(
            onClick = { showDeleteDialog = true },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(top = 20.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
            ),
        ) {
            Text(stringResource(R.string.provider_detail_delete_provider))
        }

        Spacer(modifier = Modifier.height(32.dp))
    }

    // [T-codex-dynamic-discovery GH#319] An expired / revoked Codex credential
    // must be named as such. Without this the refresh would quietly fall back
    // to the built-in list and look like it worked.
    if (refreshAuthError) {
        MinisAlertDialog(
            onDismissRequest = { refreshAuthError = false },
            title = stringResource(R.string.provider_refresh_auth_failed_title),
            text = stringResource(R.string.provider_refresh_auth_failed_body),
            // Both buttons dismiss: this is an acknowledgement, not a choice.
            // MinisAlertDialog always renders two, and rather than invent a
            // second action that would only pretend to do something, the real
            // next step ("sign in again") is stated in the body — the sign-in
            // control is the Credential row on this same screen.
            confirmText = stringResource(R.string.ok),
            dismissText = stringResource(R.string.common_close),
            onConfirm = { refreshAuthError = false },
        )
    }

    if (showDeleteDialog) {
        MinisAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = stringResource(R.string.provider_detail_delete_provider),
            text = stringResource(R.string.provider_detail_delete_provider_confirm, instance.label),
            confirmText = stringResource(R.string.common_delete),
            isDestructive = true,
            onConfirm = {
                deleted = true
                providerRepository.removeInstance(instanceId)
                AppLogger.info(TAG, "Deleted provider instance ${instance.id} (${instance.label})")
                showDeleteDialog = false
                onBack()
            },
        )
    }

    // T143: per-entry delete confirmation. removeEntry also strips the entry
    // from any modelGroups it belongs to (see ProviderRepository L304-306),
    // so the StateFlow update propagates the row removal everywhere.
    entryToDelete?.let { e ->
        MinisAlertDialog(
            onDismissRequest = { entryToDelete = null },
            title = stringResource(R.string.provider_detail_delete_model),
            text = stringResource(R.string.provider_detail_delete_model_confirm, e.model.displayName),
            confirmText = stringResource(R.string.common_delete),
            isDestructive = true,
            onConfirm = {
                providerRepository.removeEntry(e.id)
                AppLogger.info(TAG, "Deleted model entry ${e.id} (${e.model.displayName})")
                entryToDelete = null
            },
        )
    }
}

// ─── Credential blocks ─────────────────────────────────────────────────────────

/**
 * [T-android-copilot-not-connected] Stands in for a credential that exists but
 * has no displayable form — Copilot's GitHub token, which the user never types
 * and which should not be rendered even masked. Only its non-emptiness is read.
 */
private const val OAUTH_CONNECTED_PLACEHOLDER = "oauth"

@Composable
private fun OAuthCredentialBlock(
    instance: com.openminis.app.data.model.ProviderInstance,
    storedKey: String,
    providerRepository: ProviderRepository,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    // [T-android-openai-oauth-signout-signin-stuck] Drive the Sign In / Sign Out
    // toggle off LOCAL Compose state instead of the `storedKey` parameter, which
    // is read once per parent composition (a plain val) and never updates after
    // a sign-out/sign-in. Without this the screen kept showing "Sign Out" after a
    // logout (UI never refreshed) AND the Sign In branch was never reached
    // because its gate was the same stale `storedKey.isNotEmpty()` — so a failed
    // sign-out left Sign In dead too. `displayedKey` mirrors the live credential
    // so the masked token / connected dot refresh together. Mirrors iOS
    // ProviderInstanceDetailView's `oauthRefreshTrigger.toggle()`.
    var displayedKey by remember(instance.id) { mutableStateOf(storedKey) }
    var isAuthenticating by remember(instance.id) { mutableStateOf(false) }
    // [T-android-oauth-foreground-exchange] Sign-in progress and failure, made
    // visible. Before, a pending sign-in looked identical to signed-out, and a
    // failure was only written to the log — after authorizing Anthropic in the
    // browser the user came back to an unchanged screen and no explanation.
    var authError by remember(instance.id) { mutableStateOf<String?>(null) }
    val oauthPhase by com.openminis.app.auth.OAuthForegroundGate.phase.collectAsStateWithLifecycle()
    // [T-kimi-oauth] Device-code dialog state for Kimi re-auth (see
    // AddProviderScreen.OAuthConfigSection for the rationale).
    var kimiDeviceAuth by remember(instance.id) {
        mutableStateOf<com.openminis.app.auth.KimiDeviceFlow.DeviceAuthorization?>(null)
    }
    var copilotDeviceAuth by remember(instance.id) {
        mutableStateOf<com.openminis.app.auth.CopilotDeviceFlow.DeviceAuthorization?>(null)
    }
    var showCopilotDisclaimer by remember(instance.id) { mutableStateOf(false) }
    var kimiLoginJob by remember(instance.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    kimiDeviceAuth?.let { auth ->
        KimiDeviceLoginDialog(
            userCode = auth.userCode,
            verificationUrl = auth.openUrl,
            onCancel = {
                kimiLoginJob?.cancel()
                kimiDeviceAuth = null
            },
        )
    }
    copilotDeviceAuth?.let { auth ->
        KimiDeviceLoginDialog(
            userCode = auth.userCode,
            verificationUrl = auth.verificationUri,
            onCancel = {
                kimiLoginJob?.cancel()
                copilotDeviceAuth = null
            },
            title = stringResource(R.string.copilot_login_title),
            instructions = stringResource(R.string.copilot_login_instructions),
        )
    }

    // [T-oauth-keep-credentials] Refresh rejected: the credential is kept (never
    // auto-deleted) but unusable until the user signs in again.
    var needsReauth by remember(instance.id) {
        mutableStateOf(com.openminis.app.auth.OAuthManager.needsReauth(context, instance.id))
    }

    // Shared by the Sign In button and, for a rejected refresh, Sign In Again.
    fun beginSignIn() {
        if (isAuthenticating) return
        isAuthenticating = true
        authError = null
        com.openminis.app.auth.OAuthForegroundGate.begin()
        kimiLoginJob = scope.launch {
            try {
                val token = when (instance.providerType) {
                    ProviderType.kimiCode ->
                        com.openminis.app.auth.KimiOAuthManager.login(
                            context, instance.id, providerRepository,
                            onDeviceCode = { auth -> kimiDeviceAuth = auth },
                        ).also { kimiDeviceAuth = null }
                    ProviderType.githubCopilot ->
                        com.openminis.app.auth.CopilotOAuthManager.login(
                            context, instance.id,
                            onDeviceCode = { auth -> copilotDeviceAuth = auth },
                        ).also { copilotDeviceAuth = null }
                    ProviderType.anthropic ->
                        com.openminis.app.auth.ClaudeOAuthManager.login(
                            context, instance.id, providerRepository,
                        )
                    ProviderType.openAI,
                    ProviderType.openAIResponses ->
                        com.openminis.app.auth.OpenAIOAuthManager.login(
                            context, instance.id, providerRepository,
                        )
                    ProviderType.openRouter ->
                        com.openminis.app.auth.OpenRouterOAuthManager.login(
                            context, instance.id, providerRepository,
                        )
                    ProviderType.xAI ->
                        com.openminis.app.auth.XAIOAuthManager.login(
                            context, instance.id, providerRepository,
                        )
                    else -> null
                }
                // login() persists the token via providerRepository.saveApiKey
                // (or CopilotOAuthManager's own two-tier store); reflect it locally
                // so the UI flips to connected immediately.
                if (token != null) {
                    displayedKey = if (instance.providerType == ProviderType.githubCopilot) {
                        OAUTH_CONNECTED_PLACEHOLDER
                    } else {
                        providerRepository.loadApiKey(instance.id) ?: token
                    }
                    needsReauth = false
                    AppLogger.info(TAG, "OAuth signed in for ${instance.id}")
                    providerRepository.triggerAsyncModelReconcile(instance.id, forceRefresh = true)
                }
            } catch (e: Exception) {
                // A cancelled sign-in (user backed out, screen left) is not
                // an error to show.
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLogger.warning(TAG, "OAuth sign-in failed for ${instance.id}: ${e.message}")
                authError = if (e is com.openminis.app.auth.OAuthNetworkUnreachableException) {
                    context.getString(R.string.add_provider_oauth_network_unreachable)
                } else {
                    context.getString(
                        R.string.oauth_sign_in_failed,
                        e.message ?: e.javaClass.simpleName,
                    )
                }
            } finally {
                isAuthenticating = false
                kimiDeviceAuth = null
                copilotDeviceAuth = null
                com.openminis.app.auth.OAuthForegroundGate.end()
            }
        }
    }

    fun startSignIn() {
        if (instance.providerType == ProviderType.githubCopilot &&
            !com.openminis.app.util.CopilotFeatureFlag.hasAcceptedConsent(context)
        ) {
            showCopilotDisclaimer = true
        } else {
            beginSignIn()
        }
    }

    if (showCopilotDisclaimer) {
        CopilotDisclaimerDialog(
            onAccept = {
                com.openminis.app.util.CopilotFeatureFlag.recordConsent(context)
                showCopilotDisclaimer = false
                beginSignIn()
            },
            onCancel = { showCopilotDisclaimer = false },
        )
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "OAuth",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.width(8.dp))
        if (displayedKey.isNotEmpty()) {
            Text(
                maskedKey(displayedKey),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .size(8.dp)
                    .background(
                        if (needsReauth) MaterialTheme.colorScheme.error else Color(0xFF10B981),
                        CircleShape,
                    ),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
            Text(
                if (isAuthenticating) stringResource(R.string.oauth_status_signing_in) else "Not connected",
                color = if (isAuthenticating) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
    if (displayedKey.isNotEmpty() && needsReauth) {
        Text(
            stringResource(R.string.provider_oauth_sign_in_expired_detail),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(modifier = Modifier.height(8.dp))
        MinisSmallButton(
            enabled = !isAuthenticating,
            onClick = { startSignIn() },
        ) {
            Text(stringResource(R.string.provider_oauth_sign_in_again))
        }
        OAuthProgressLine(isAuthenticating = isAuthenticating, phase = oauthPhase, error = authError)
        Spacer(modifier = Modifier.height(8.dp))
    }
    if (displayedKey.isNotEmpty()) {
        MinisSmallButton(
            onClick = {
                // [T-android-openai-oauth-signout-signin-stuck] A real sign-out
                // must clear BOTH credential stores: (1) the persisted OAuth
                // token blob (access + refresh_token + expire_at, plus any manual
                // bearer / account_id) via OAuthManager.logout(), and (2) the
                // apiKey mirror that ProviderFactory.loadApiKey() reads. Before
                // this fix only deleteApiKey() ran, so the refresh_token survived
                // and validAccessToken() silently re-minted an access token —
                // the user stayed effectively logged in. Then flip local state so
                // the UI swaps to the Sign In button immediately.
                com.openminis.app.auth.OAuthManager.forInstance(context, instance)?.logout()
                providerRepository.deleteApiKey(instance.id)
                displayedKey = ""
                needsReauth = false
                AppLogger.info(TAG, "OAuth signed out for ${instance.id} (tokens + apiKey cleared)")
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.error,
            ),
        ) {
            Text(stringResource(R.string.provider_detail_sign_out))
        }
    } else {
        MinisSmallButton(
            // Disabled while a sign-in runs, rather than silently ignoring taps.
            enabled = !isAuthenticating,
            onClick = { startSignIn() },
        ) {
            Text(stringResource(R.string.provider_detail_sign_in))
        }
        OAuthProgressLine(isAuthenticating = isAuthenticating, phase = oauthPhase, error = authError)
    }
}

/**
 * [T-android-oauth-foreground-exchange] What a sign-in is doing right now, or
 * why it failed. The waiting line is the point: without it, coming back from
 * the browser looked exactly like never having started.
 */
@Composable
private fun OAuthProgressLine(
    isAuthenticating: Boolean,
    phase: com.openminis.app.auth.OAuthForegroundGate.Phase?,
    error: String?,
) {
    if (isAuthenticating) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 8.dp),
        ) {
            com.openminis.app.ui.theme.ExpressiveLoadingIndicator(
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                stringResource(
                    if (phase == com.openminis.app.auth.OAuthForegroundGate.Phase.COMPLETING) {
                        R.string.oauth_completing_sign_in
                    } else {
                        R.string.oauth_waiting_for_authorization
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else if (error != null) {
        Text(
            error,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun ApiKeyCredentialBlock(
    storedKey: String,
    keyVisible: Boolean,
    onToggleVisibility: () -> Unit,
    isEditing: Boolean,
    editValue: String,
    onEditValueChange: (String) -> Unit,
    onBeginEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSave: () -> Unit,
    allowEmptySave: Boolean = false,
) {
    if (isEditing) {
        SectionTextField(
            value = editValue,
            onValueChange = onEditValueChange,
            singleLine = true,
            visualTransformation = if (keyVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(shapes = androidx.compose.material3.IconButtonDefaults.shapes(), onClick = onToggleVisibility) {
                    Icon(
                        if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (keyVisible) "Hide" else "Show",
                    )
                }
            },
            fieldModifier = Modifier.bringIntoViewOnFocus(),
        )
        Row(modifier = Modifier.padding(top = 8.dp)) {
            // [T-android-settings-ui-md3] #4 + #12 Cancel is the SECONDARY action:
            // a neutral outlined pill (onSurfaceVariant content/border), forming
            // the standard MD3 outlined-vs-filled pair with the filled Save below.
            // Previously a primary-teal text button — indistinguishable from Save.
            MinisSmallOutlinedButton(
                onClick = onCancelEdit,
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Text(stringResource(R.string.common_cancel))
            }
            Spacer(modifier = Modifier.width(8.dp))
            MinisSmallButton(onClick = onSave, enabled = allowEmptySave || editValue.isNotBlank()) {
                Text(stringResource(R.string.provider_detail_save_key))
            }
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (storedKey.isEmpty()) {
                Text(
                    text = if (allowEmptySave) {
                        stringResource(R.string.provider_no_key_required)
                    } else {
                        stringResource(R.string.provider_list_no_api_key)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = if (keyVisible) storedKey else maskedKey(storedKey),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.weight(1f),
                )
                IconButton(shapes = androidx.compose.material3.IconButtonDefaults.shapes(), onClick = onToggleVisibility) {
                    Icon(
                        if (keyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (keyVisible) "Hide" else "Show",
                    )
                }
            }
            MinisSmallTextButton(onClick = onBeginEdit) {
                Text(stringResource(R.string.common_edit))
            }
        }
    }
}

private fun maskedKey(key: String): String {
    if (key.length <= 10) return key.replace(Regex("."), "•")
    return key.take(6) + "..." + key.takeLast(4)
}

/**
 * Export the provider instance as JSON and hand it to the system share sheet
 * via FileProvider. Mirrors iOS `ProviderShareSheet` — writes a <label>.json
 * file to app-scoped cache and emits ACTION_SEND with a content:// URI.
 */
private fun exportProviderInstance(
    context: android.content.Context,
    providerRepository: ProviderRepository,
    instance: com.openminis.app.data.model.ProviderInstance,
) {
    val json = providerRepository.exportInstanceJSON(instance.id) ?: return
    val safeLabel = instance.label.ifBlank { "provider" }
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
    val dir = java.io.File(context.cacheDir, "shared").apply { mkdirs() }
    val file = java.io.File(dir, "$safeLabel.json")
    runCatching { file.writeText(json) }.onFailure { return }

    val uri = try {
        androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
    } catch (_: Throwable) {
        return
    }

    val sendIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "application/json"
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        putExtra(android.content.Intent.EXTRA_SUBJECT, "$safeLabel.json")
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = android.content.Intent.createChooser(sendIntent, "Export provider").apply {
        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(chooser)
}

/**
 * Manual Bearer Token section for OAuth providers. Mirrors iOS
 * `manualOAuthTokenSection` — when set, the static token bypasses the OAuth
 * refresh flow entirely and is sent verbatim as `Authorization: Bearer …`.
 */
@Composable
private fun ManualBearerTokenSection(
    instance: com.openminis.app.data.model.ProviderInstance,
    context: android.content.Context,
    onTokenChanged: () -> Unit = {},
) {
    val manager = remember(instance.id) {
        com.openminis.app.auth.OAuthManager.forInstance(context, instance)
    }
    var reloadTick by remember(instance.id) { mutableStateOf(0) }
    val stored = remember(instance.id, reloadTick) { manager?.loadManualBearerToken() }
    val hasToken = !stored.isNullOrEmpty()

    var isEditing by remember(instance.id) { mutableStateOf(false) }
    var draft by remember(instance.id) { mutableStateOf("") }

    if (isEditing) {
        SectionTextField(
            value = draft,
            onValueChange = { draft = it },
            singleLine = false,
            placeholder = stringResource(R.string.provider_detail_paste_bearer_token),
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            fieldModifier = Modifier.bringIntoViewOnFocus(),
        )
        Row(modifier = Modifier.padding(top = 8.dp)) {
            // [T-android-settings-ui-md3] #4 + #12 neutral outlined Cancel (see
            // the API-key edit pair above) paired with the filled Save.
            MinisSmallOutlinedButton(
                onClick = {
                    isEditing = false
                    draft = ""
                },
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Text(stringResource(R.string.common_cancel))
            }
            Spacer(modifier = Modifier.width(8.dp))
            MinisSmallButton(
                onClick = {
                    val cleaned = draft.replace(Regex("\\s+"), "")
                    if (cleaned.isNotEmpty() && manager != null) {
                        manager.saveManualBearerToken(cleaned)
                        onTokenChanged()
                        AppLogger.info(TAG, "Manual bearer token set for ${instance.id}")
                        draft = ""
                        isEditing = false
                        reloadTick++
                    }
                },
                enabled = draft.isNotBlank(),
            ) {
                Text(stringResource(R.string.provider_detail_save_token))
            }
        }
        return
    }

    if (hasToken) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Configured",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .size(8.dp)
                    .background(Color(0xFF10B981), CircleShape),
            )
        }
        Row(modifier = Modifier.padding(top = 8.dp)) {
            MinisSmallOutlinedButton(onClick = {
                draft = ""
                isEditing = true
            }) {
                Text(stringResource(R.string.common_change))
            }
            Spacer(modifier = Modifier.width(8.dp))
            MinisSmallOutlinedButton(
                onClick = {
                    manager?.deleteManualBearerToken()
                    onTokenChanged()
                    AppLogger.info(TAG, "Manual bearer token removed for ${instance.id}")
                    reloadTick++
                },
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(stringResource(R.string.common_remove))
            }
        }
    } else {
        MinisSmallOutlinedButton(onClick = {
            draft = ""
            isEditing = true
        }) {
            Text(stringResource(R.string.provider_detail_set_manual_bearer_token))
        }
    }
}

/** Input modalities that get a (muted) capability badge in the model list. */
private val modalityIconKeys = setOf("image", "pdf", "audio", "video")

/** Output modalities that get a (tinted, generate-style) badge in the model list. */
private val modalityOutputIconKeys = setOf("image", "audio", "video")

/**
 * [T-android-model-capability-output-tags] Capability badges for one model row.
 * Input modalities render in the muted onSurfaceVariant tint; output modalities
 * render in the primary tint with "generate"-style glyphs so a generator (e.g.
 * gpt-image-2 image_output) is visibly distinct from a model that merely accepts
 * that modality as input. Mirrors iOS ProviderInstanceDetailView.modalityIcons.
 */
@Composable
private fun ModalityIconsRow(
    inputModalities: List<String>,
    outputModalities: List<String>,
) {
    val inputTint = MaterialTheme.colorScheme.onSurfaceVariant
    val outputTint = MaterialTheme.colorScheme.primary
    val size = Modifier.size(14.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Input badges (muted).
        if ("image" in inputModalities) Icon(Icons.Default.Image, contentDescription = stringResource(R.string.modeldetail_image_input), tint = inputTint, modifier = size)
        if ("pdf" in inputModalities) Icon(Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = stringResource(R.string.modeldetail_pdf_input), tint = inputTint, modifier = size)
        if ("audio" in inputModalities) Icon(Icons.Default.Mic, contentDescription = stringResource(R.string.modeldetail_audio_input), tint = inputTint, modifier = size)
        if ("video" in inputModalities) Icon(Icons.Default.Videocam, contentDescription = stringResource(R.string.modeldetail_video_input), tint = inputTint, modifier = size)
        // Output badges (tinted, generate-style glyphs).
        if ("image" in outputModalities) Icon(Icons.Default.AddPhotoAlternate, contentDescription = stringResource(R.string.modeldetail_image_output), tint = outputTint, modifier = size)
        if ("audio" in outputModalities) Icon(Icons.Default.VolumeUp, contentDescription = stringResource(R.string.modeldetail_audio_output), tint = outputTint, modifier = size)
        if ("video" in outputModalities) Icon(Icons.Default.MovieCreation, contentDescription = stringResource(R.string.modeldetail_video_output), tint = outputTint, modifier = size)
    }
}
