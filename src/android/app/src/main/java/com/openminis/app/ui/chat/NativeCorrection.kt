package com.openminis.app.ui.chat

import org.json.JSONArray
import org.json.JSONObject

/** The database stores a normal user text part. The display hint is never sent to the model. */
internal object NativeCorrection {
    fun json(text: String): String = JSONArray().put(JSONObject()
        .put("type", "text").put("value", text).put("liveCorrection", true)).toString()

    fun block(id: String, text: String) = AssistantBlock(
        id = "steer_$id", kind = "info", toolName = "steer", toolTitle = "Steering",
        content = ToolResultSteering.formatInfoLabel(listOf(text)), toolArgs = text,
    )
}
