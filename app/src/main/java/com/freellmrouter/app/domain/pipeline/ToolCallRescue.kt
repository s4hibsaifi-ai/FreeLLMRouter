package com.freellmrouter.app.domain.pipeline

import com.freellmrouter.app.domain.model.ToolCall
import com.freellmrouter.app.domain.model.ToolCallFunction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

object ToolCallRescue {
    private val json = Json { ignoreUnknownKeys = true }
    private val xmlRegex = Regex("<tool_call>\\s*(.*?)\\s*</tool_call>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val fenceRegex = Regex("```(?:json)?\\s*(.*?)\\s*```", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    fun rescueIfNeeded(content: String?, toolsPresent: Boolean): List<ToolCall>? {
        if (!toolsPresent || content.isNullOrBlank()) return null
        val candidates = mutableListOf<String>()
        xmlRegex.findAll(content).forEach { candidates += it.groupValues[1].trim() }
        if (candidates.isEmpty()) {
            fenceRegex.findAll(content).forEach { candidates += it.groupValues[1].trim() }
        }
        if (candidates.isEmpty()) {
            val trimmed = content.trim()
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) {
                candidates += trimmed.substring(start, end + 1)
            }
        }

        val parsed = mutableListOf<ToolCall>()
        for (raw in candidates) {
            val elem = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: continue
            when (elem) {
                is JsonObject -> toToolCall(elem, parsed.size)?.let { parsed += it }
                is JsonArray -> elem.forEach { item ->
                    if (item is JsonObject) toToolCall(item, parsed.size)?.let { parsed += it }
                }
                else -> {}
            }
        }
        return parsed.takeIf { it.isNotEmpty() }
    }

    private fun toToolCall(obj: JsonObject, index: Int): ToolCall? {
        val fnObj = (obj["function"] as? JsonObject) ?: obj
        val name = (fnObj["name"] as? JsonPrimitive)?.content?.trim().orEmpty()
        if (name.isEmpty()) return null
        val argsElem: JsonElement = fnObj["arguments"] ?: fnObj["parameters"] ?: JsonObject(emptyMap())
        val argsStr = when (argsElem) {
            is JsonPrimitive -> if (argsElem.isString) argsElem.content else argsElem.toString()
            else -> argsElem.toString()
        }
        val id = (obj["id"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: "call_rescue_${index + 1}"
        return ToolCall(
            id = id,
            type = "function",
            function = ToolCallFunction(name = name, arguments = argsStr)
        )
    }
}
