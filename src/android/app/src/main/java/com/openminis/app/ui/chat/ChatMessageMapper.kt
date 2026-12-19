package com.openminis.app.ui.chat

import android.net.Uri
import android.util.Log
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.ImageBudget
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Bidirectional persistence mapper converting Room [MessageEntity] rows into:
 *  - [ChatMessage] UI bubbles (merging consecutive assistant turns and pairing
 *    `toolResult` rows back onto their originating `toolUse` blocks), and
 *  - [LLMMessage] outbound history items (re-hydrating pasted media blocks and
 *    downscaling saved original images for model ingestion).
 *
 * Extracted from `ChatViewModel` so database hydration is decoupled from UI
 * coroutine state and directly unit-testable.
 */
object ChatMessageMapper {

    private const val TAG = "ChatMessageMapper"
    private const val LEGACY_CANCELLED_MARKER = "[cancelled by user]"

    private data class ToolResultData(val output: String, val success: Boolean)

    /**
     * Convert persisted [MessageEntity] rows into UI [ChatMessage] bubbles.
     */
    fun toChatMessages(
        entities: List<MessageEntity>,
        mediaBaseDir: File,
        cancelledMarker: String = ChatViewModel.CANCELLED_MARKER,
    ): List<ChatMessage> {
        // Pass 1: index all toolResult entries by toolUseId
        val toolResultMap = mutableMapOf<String, ToolResultData>()
        val resultOnly = BooleanArray(entities.size)
        val notes = mutableMapOf<String, MutableList<AssistantBlock>>()
        var previousAssistant: String? = null
        for ((row, entity) in entities.withIndex()) {
            if (entity.role != "user") {
                previousAssistant = entity.id.takeIf { entity.role == "assistant" }
                continue
            }
            try {
                val array = JSONArray(entity.partsJson)
                val parent = previousAssistant
                val note = array.optJSONObject(0)
                if (parent != null && array.length() == 1 && note?.optString("type") == "text" &&
                    note.optBoolean("liveCorrection", false)) {
                    notes.getOrPut(parent) { mutableListOf() }.add(NativeCorrection.block(entity.id, note.optString("value")))
                    resultOnly[row] = true
                    continue
                }
                var onlyResults = true
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    if (obj.optString("type") == "toolResult") {
                        val value = obj.getJSONObject("value")
                        val toolUseId = value.optString("toolUseId", "")
                        if (toolUseId.isNotEmpty()) {
                            toolResultMap[toolUseId] = ToolResultData(
                                output = value.optString("output", ""),
                                success = value.optBoolean("success", true),
                            )
                        }
                    } else onlyResults = false
                }
                resultOnly[row] = onlyResults
                if (!onlyResults) previousAssistant = null
            } catch (_: Exception) {
                // Skip malformed row
            }
        }

        // Pass 2: build UI bubbles and merge consecutive assistant turns
        return entities.mapIndexedNotNull { row, entity ->
            // These rows have already populated toolResultMap and produce no bubble.
            if (resultOnly[row]) return@mapIndexedNotNull null
            var text = ""
            val blocks = mutableListOf<AssistantBlock>()
            val restoredImageUris = mutableListOf<Uri>()
            val restoredImageNames = mutableListOf<String>()
            val restoredFileNames = mutableListOf<String>()
            val restoredAttachmentUris = mutableListOf<Uri>()

            if (entity.role == "assistant" && !entity.reasoningContent.isNullOrEmpty()) {
                blocks.add(
                    AssistantBlock(
                        id = "thinking_restored_${entity.id}",
                        kind = "thinking",
                        content = entity.reasoningContent,
                        toolTitle = "Thinking",
                        toolStatus = ToolBlockStatus.SUCCESS,
                    )
                )
            }

            try {
                val array = JSONArray(entity.partsJson)
                var textBlockCounter = 0
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    when (obj.optString("type")) {
                        "text" -> {
                            val raw = obj.optString("value", "")
                            val cleaned = ChatPayloadCodec.stripAttachedFilesXml(
                                ChatPayloadCodec.stripSystemReminders(raw)
                            ).let { if (it != raw) it.trim() else it }
                            if (cleaned.isEmpty()) continue
                            text += cleaned
                            if (entity.role == "assistant") {
                                blocks.add(
                                    AssistantBlock(
                                        id = "text_restored_${entity.id}_${textBlockCounter++}",
                                        kind = "text",
                                        content = cleaned,
                                    )
                                )
                            }
                        }
                        "toolUse" -> {
                            val value = obj.getJSONObject("value")
                            val toolId = value.optString("toolUseId", "")
                            if (toolId.startsWith("thinking_")) continue
                            val toolInput = value.optString("input", "")
                            val result = toolResultMap[toolId]
                            val timing = com.openminis.app.tools.ToolTiming.decode(value.optJSONArray("timingV1"))
                            val extractedSteer = result?.output?.let { ToolResultSteering.extractForDisplay(it) }
                            val displayOutput = extractedSteer?.cleanToolOutput ?: result?.output.orEmpty()
                            val pageURL = value.optString("pageURL", "").ifEmpty { null }
                            val imgPath = value.optString("imageFilePath", "").ifEmpty { null }
                            blocks.add(
                                AssistantBlock(
                                    id = toolId,
                                    kind = "tool_use",
                                    toolName = value.optString("name", ""),
                                    toolTitle = value.optString("description", ""),
                                    toolArgs = toolInput,
                                    content = ChatPayloadCodec.snapshotTail(displayOutput, 80),
                                    toolStatus = when {
                                        result == null -> ToolBlockStatus.SUCCESS
                                        !result.success && (
                                            displayOutput.startsWith(cancelledMarker) ||
                                                displayOutput.startsWith(LEGACY_CANCELLED_MARKER)
                                        ) -> ToolBlockStatus.CANCELLED
                                        result.success -> ToolBlockStatus.SUCCESS
                                        else -> ToolBlockStatus.FAILED
                                    },
                                    timing = timing,
                                    durationMs = timing?.runMs ?: 0L,
                                    browserURL = pageURL,
                                    imageFilePath = imgPath,
                                    thoughtSignature = value.optString("thoughtSignature", "").ifEmpty { null },
                                )
                            )
                            extractedSteer?.steeringText?.let { steerText ->
                                blocks.add(
                                    AssistantBlock(
                                        id = "steer_restored_${entity.id}_$toolId",
                                        kind = "info",
                                        toolName = "steer",
                                        toolTitle = "Steering",
                                        content = ToolResultSteering.formatInfoLabel(listOf(steerText)),
                                        toolArgs = steerText,
                                    )
                                )
                            }
                        }
                        "mediaRef" -> {
                            if (entity.role != "user") continue
                            val value = obj.optJSONObject("value") ?: continue
                            val rel = value.optString("relativePath", "")
                            if (rel.isEmpty()) continue
                            val file = File(mediaBaseDir, rel)
                            if (!file.exists()) continue
                            val mime = value.optString("mimeType", "")
                            val name = value.optString("originalFileName", "").ifEmpty { file.name }
                            if (mime.startsWith("image/")) {
                                restoredImageUris.add(Uri.fromFile(file))
                                restoredImageNames.add(name)
                            } else {
                                restoredAttachmentUris.add(Uri.fromFile(file))
                                restoredFileNames.add(name)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "toChatMessages: failed to parse partsJson for id=${entity.id} " +
                        "len=${entity.partsJson.length} role=${entity.role}: ${e.javaClass.simpleName}: ${e.message}",
                )
                text = "(message could not be parsed: ${e.javaClass.simpleName}, ${entity.partsJson.length} bytes)"
            }

            if (entity.role == "user" && text.isBlank() && restoredImageUris.isEmpty() && restoredAttachmentUris.isEmpty()) return@mapIndexedNotNull null
            if (entity.role == "assistant" && text.isBlank() && blocks.isEmpty() && entity.errorInfo.isNullOrBlank()) {
                return@mapIndexedNotNull null
            }

            notes[entity.id]?.let { blocks.addAll(it) }
            ChatMessage(
                id = entity.id,
                role = entity.role,
                content = text,
                imageUris = restoredImageUris,
                attachmentNames = restoredImageNames + restoredFileNames,
                attachmentUris = restoredAttachmentUris,
                toolBlocks = blocks,
                sourceDbIds = listOf(entity.id) + notes[entity.id].orEmpty().map { it.id.removePrefix("steer_") },
                tokenUsage = if (entity.role == "assistant") ChatTokenUsage.parse(entity.tokenUsage) else null,
                completedAt = if (entity.role == "assistant") entity.createdAt else null,
                error = entity.errorInfo?.takeIf { it.isNotBlank() },
                modelId = if (entity.role == "assistant") entity.modelId else null,
                modelDisplayName = if (entity.role == "assistant") entity.modelDisplayName else null,
                providerType = if (entity.role == "assistant") entity.providerType else null,
            )
        }.let { messages ->
            val merged = mutableListOf<ChatMessage>()
            var i = 0
            while (i < messages.size) {
                val first = messages[i++]
                if (first.role != "assistant" || messages.getOrNull(i)?.role != "assistant") {
                    merged.add(first)
                    continue
                }
                // Materialize one merged bubble per run. The latest occurrence of
                // each block wins, at its latest position. Keep the first row's
                // attachments and the last non-null metadata exactly as before.
                val blocksById = linkedMapOf<String, AssistantBlock>()
                val ids = ArrayList<String>()
                val content = StringBuilder()
                var blank = true
                var error = first.error
                var tokens = first.tokenUsage
                var completed = first.completedAt
                var model = first.modelId
                var modelName = first.modelDisplayName
                var provider = first.providerType
                i--
                while (i < messages.size && messages[i].role == "assistant") {
                    val msg = messages[i++]
                    for (block in msg.toolBlocks) {
                        blocksById.remove(block.id)
                        blocksById[block.id] = block
                    }
                    if (blank) {
                        content.setLength(0)
                        content.append(msg.content)
                        blank = msg.content.isBlank()
                    } else if (msg.content.isNotBlank()) content.append("\n\n").append(msg.content)
                    ids.addAll(msg.sourceDbIds)
                    error = msg.error ?: error
                    tokens = msg.tokenUsage ?: tokens
                    completed = msg.completedAt ?: completed
                    model = msg.modelId ?: model
                    modelName = msg.modelDisplayName ?: modelName
                    provider = msg.providerType ?: provider
                }
                merged.add(first.copy(
                    id = messages[i - 1].id, content = content.toString(),
                    toolBlocks = blocksById.values.toList(), sourceDbIds = ids,
                    error = error, tokenUsage = tokens, completedAt = completed,
                    modelId = model, modelDisplayName = modelName, providerType = provider,
                ))
            }
            merged
        }
    }

    /**
     * Convert a single [MessageEntity] row into an [LLMMessage] for agent history replay.
     */
    fun toLLMMessage(
        entity: MessageEntity,
        mediaBaseDir: File,
        visionPlaceholderProvider: (String?) -> String?,
    ): LLMMessage {
        val role = if (entity.role == "user") LLMMessage.Role.USER else LLMMessage.Role.ASSISTANT
        val contentParts = mutableListOf<AgentContentPart>()
        val imageParts = mutableListOf<LLMMessage.ImagePart>()
        val inputFiles = mutableListOf<LLMMessage.InputFile>()
        var textContent = ""

        try {
            val array = JSONArray(entity.partsJson)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                when (obj.optString("type")) {
                    "text" -> {
                        val value = obj.optString("value", "")
                        if (value.contains("<user-attached-files>")) {
                            contentParts.add(AgentContentPart.Text(value))
                        } else {
                            textContent += value
                            contentParts.add(AgentContentPart.Text(value))
                        }
                    }
                    "toolUse" -> {
                        val v = obj.getJSONObject("value")
                        val inputStr = v.optString("input", "{}")
                        val inputJson = try { JSONObject(inputStr) } catch (_: Exception) { JSONObject() }
                        contentParts.add(
                            AgentContentPart.ToolUse(
                                id = v.optString("toolUseId", ""),
                                name = v.optString("name", ""),
                                input = inputJson,
                                thoughtSignature = v.optString("thoughtSignature", "").ifEmpty { null },
                            )
                        )
                    }
                    "toolResult" -> {
                        val v = obj.getJSONObject("value")
                        contentParts.add(
                            AgentContentPart.ToolResult(
                                id = v.optString("toolUseId", ""),
                                name = v.optString("name", ""),
                                content = v.optString("output", ""),
                                isError = !v.optBoolean("success", true),
                            )
                        )
                    }
                    "mediaRef" -> {
                        val v = obj.optJSONObject("value") ?: continue
                        val rel = v.optString("relativePath", "")
                        if (rel.isEmpty()) continue
                        val mime = v.optString("mimeType", "image/jpeg")

                        if (PastedMedia.isPastedRef(mime, v.optString("originalFileName", null))) {
                            val pf = File(mediaBaseDir, rel)
                            val body = try {
                                if (pf.exists()) pf.readText(Charsets.UTF_8) else null
                            } catch (e: Exception) {
                                AppLogger.warning(TAG, "[Paste] restore failed for $rel: ${e.message}")
                                null
                            }
                            val resolved = body ?: PastedMedia.MISSING_PLACEHOLDER
                            if (body == null) {
                                AppLogger.warning(
                                    TAG,
                                    "[Paste] missing pasted file for $rel — substituting placeholder",
                                )
                            }
                            textContent += resolved
                            contentParts.add(AgentContentPart.Text(resolved))
                            continue
                        }

                        if (!mime.startsWith("image/")) {
                            // Only explicit chat attachments, never arbitrary paths found in text, tool
                            // results, or unmarked files from a previous release or another provider.
                            val owner = v.optString("openAIInputOwner", "")
                            if (role == LLMMessage.Role.USER && owner.isNotBlank()) {
                                val file = runCatching { File(mediaBaseDir, rel).canonicalFile }.getOrNull() ?: continue
                                if (file.toPath().startsWith(mediaBaseDir.canonicalFile.toPath()) && file.isFile) {
                                    inputFiles.add(LLMMessage.InputFile(file, v.optString("originalFileName", file.name), mime, owner,
                                        v.optInt("pcmRate").takeIf { it in 8000..48000 }))
                                }
                            }
                            continue
                        }
                        val file = File(mediaBaseDir, rel)
                        if (!file.exists()) continue
                        val original = try { file.readBytes() } catch (_: Exception) { continue }
                        val restoredPath = v.optString("linuxPath", "").ifEmpty { null }
                        val downscaled = ImageBudget.downscaleForModel(file, original)
                        val bytes = downscaled?.bytes ?: original
                        val sendMime = downscaled?.mimeType ?: mime
                        val restoredPlaceholder = visionPlaceholderProvider(restoredPath)
                        imageParts.add(
                            LLMMessage.ImagePart(
                                bytes,
                                sendMime,
                                linuxPath = restoredPath,
                                noVisionPlaceholder = restoredPlaceholder,
                            )
                        )
                        contentParts.add(
                            AgentContentPart.ImageData(
                                bytes,
                                sendMime,
                                linuxPath = restoredPath,
                                noVisionPlaceholder = restoredPlaceholder,
                            )
                        )
                        downscaled?.let {
                            contentParts.add(AgentContentPart.Text(ImageBudget.downscaleNote(it, restoredPath)))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            textContent = entity.partsJson
            contentParts.add(AgentContentPart.Text(entity.partsJson))
        }

        return LLMMessage(
            role = role,
            content = textContent,
            imageParts = imageParts,
            inputFiles = inputFiles,
            contentParts = contentParts,
            dbMessageId = entity.id,
            reasoningContent = entity.reasoningContent,
        )
    }
}
