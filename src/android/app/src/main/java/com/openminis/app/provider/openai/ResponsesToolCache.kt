package com.openminis.app.provider.openai

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONArray
import org.json.JSONObject

/** Private to the read-only streaming path. Media/search decorators must never see this array.
 * Map.equals ignores property order and caller-owned lists/maps may change in place. Flatten
 * the exact fields emitted by toolJson / AgentToolParam.toJson in iteration order. */
internal class ResponsesToolCache {
    private var previous: List<String?>? = null
    private var schema: JSONArray? = null

    @Synchronized fun clear() {
        previous = null
        schema = null
    }

    @Synchronized fun build(
        tools: List<AgentToolDefinition>,
        encode: (AgentToolDefinition) -> JSONObject,
    ): JSONArray {
        val key = buildList<String?> {
            for (tool in tools) {
                add(tool.name)
                add(tool.description)
                parameters(tool.parameters)
                addAll(tool.required)
                add(null)
            }
        }
        if (key == previous) return checkNotNull(schema)
        val array = JSONArray()
        for (tool in tools) array.put(encode(tool))
        previous = key
        schema = array
        return array
    }

    private fun MutableList<String?>.parameters(properties: Map<String, AgentToolParam>) {
        for ((name, param) in properties) {
            add(name)
            parameter(param)
        }
        add(null)
    }

    private fun MutableList<String?>.parameter(param: AgentToolParam) {
        add(param.type)
        add(param.description)
        // Null and empty enum/properties serialize differently. A present section starts
        // with a non-null marker and every list has its own null terminator.
        param.enumValues?.let { add("enum"); addAll(it) }
        add(null)
        param.items?.let { parameter(it) }
        add(null)
        param.properties?.let { add("properties"); parameters(it) }
        add(null)
        addAll(param.required.orEmpty())
        add(null)
    }
}
