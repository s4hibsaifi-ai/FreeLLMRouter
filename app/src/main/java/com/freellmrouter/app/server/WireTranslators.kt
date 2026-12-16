package com.freellmrouter.app.server

import com.freellmrouter.app.data.db.AnalyticsSummary
import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.data.provider.EmbeddingResult
import com.freellmrouter.app.data.provider.ImageResult
import com.freellmrouter.app.data.provider.asNullableString
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.ContentPart
import com.freellmrouter.app.domain.model.ExecutionStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.TokenUsage
import com.freellmrouter.app.domain.model.ToolCall
import com.freellmrouter.app.domain.model.ToolCallFunction
import com.freellmrouter.app.domain.model.ToolDefinition
import com.freellmrouter.app.domain.model.ToolFunctionDef
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

object WireTranslators {
    val json = Json { ignoreUnknownKeys = true }

    fun openAiErrorJson(message: String, type: String = "api_error", code: String = "error"): String =
        buildJsonObject {
            put("error", buildJsonObject {
                put("message", JsonPrimitive(message))
                put("type", JsonPrimitive(type))
                put("code", JsonPrimitive(code))
            })
        }.toString()

    fun parseOpenAiChatRequest(bodyText: String): UnifiedChatRequest {
        val obj = json.parseToJsonElement(bodyText).jsonObject
        val model = obj["model"]?.jsonPrimitive?.content ?: "auto"
        val stream = obj["stream"]?.jsonPrimitive?.booleanOrNull ?: false
        val messages = obj["messages"]?.jsonArray?.map { parseOpenAiMessage(it.jsonObject) }.orEmpty()
        val tools = obj["tools"]?.jsonArray?.mapNotNull { elem ->
            val fn = elem.jsonObject["function"]?.jsonObject ?: return@mapNotNull null
            val name = fn["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            ToolDefinition(
                type = elem.jsonObject["type"]?.jsonPrimitive?.content ?: "function",
                function = ToolFunctionDef(
                    name = name,
                    description = fn["description"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
                    parameters = fn["parameters"]
                )
            )
        }.orEmpty()
        val stop = when (val s = obj["stop"]) {
            is JsonPrimitive -> listOf(s.content)
            is JsonArray -> s.mapNotNull { (it as? JsonPrimitive)?.content }
            else -> emptyList()
        }
        return UnifiedChatRequest(
            model = model,
            messages = messages,
            stream = stream,
            temperature = obj["temperature"]?.jsonPrimitive?.doubleOrNull,
            maxTokens = (obj["max_tokens"] ?: obj["max_completion_tokens"])?.jsonPrimitive?.intOrNull,
            topP = obj["top_p"]?.jsonPrimitive?.doubleOrNull,
            stop = stop,
            tools = tools,
            toolChoice = obj["tool_choice"],
            responseFormat = obj["response_format"] as? JsonObject,
            seed = obj["seed"]?.jsonPrimitive?.longOrNull,
            presencePenalty = obj["presence_penalty"]?.jsonPrimitive?.doubleOrNull,
            frequencyPenalty = obj["frequency_penalty"]?.jsonPrimitive?.doubleOrNull
        )
    }

    private fun parseOpenAiMessage(obj: JsonObject): ChatMessage {
        val role = obj["role"]?.jsonPrimitive?.content ?: "user"
        val rawContent = obj["content"]
        var textContent: String? = null
        val parts = mutableListOf<ContentPart>()
        when (rawContent) {
            is JsonPrimitive -> textContent = rawContent.content
            is JsonArray -> rawContent.forEach { p ->
                val pObj = p.jsonObject
                when (pObj["type"]?.jsonPrimitive?.content) {
                    "text", "input_text" -> pObj["text"]?.jsonPrimitive?.content?.let {
                        parts += ContentPart.TextPart(it)
                    }
                    "image_url", "input_image" -> {
                        val url = (pObj["image_url"] as? JsonObject)?.get("url").asNullableString()
                            ?: pObj["image_url"].asNullableString()
                        if (!url.isNullOrBlank()) parts += ContentPart.ImageUrlPart(url)
                    }
                }
            }
            else -> {}
        }
        val toolCalls = obj["tool_calls"]?.jsonArray?.mapNotNull { tc ->
            val tObj = tc.jsonObject
            val fn = tObj["function"]?.jsonObject ?: return@mapNotNull null
            ToolCall(
                id = tObj["id"]?.jsonPrimitive?.content ?: "call_1",
                type = tObj["type"]?.jsonPrimitive?.content ?: "function",
                function = ToolCallFunction(
                    name = fn["name"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                    arguments = fn["arguments"]?.jsonPrimitive?.content ?: "{}"
                )
            )
        }.orEmpty()
        return ChatMessage(
            role = role,
            content = textContent,
            parts = parts,
            toolCalls = toolCalls,
            toolCallId = obj["tool_call_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
            name = obj["name"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        )
    }

    fun formatOpenAiChatResponse(resp: UnifiedChatResponse): String = buildJsonObject {
        put("id", JsonPrimitive(resp.id))
        put("object", JsonPrimitive("chat.completion"))
        put("created", JsonPrimitive(System.currentTimeMillis() / 1000L))
        put("model", JsonPrimitive(resp.model))
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", JsonPrimitive(0))
                put("message", buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    if (resp.content != null) put("content", JsonPrimitive(resp.content)) else put("content", JsonNull)
                    resp.reasoning?.let { put("reasoning_content", JsonPrimitive(it)) }
                    if (resp.toolCalls.isNotEmpty()) {
                        put("tool_calls", buildJsonArray {
                            resp.toolCalls.forEach { tc ->
                                add(buildJsonObject {
                                    put("id", JsonPrimitive(tc.id))
                                    put("type", JsonPrimitive(tc.type))
                                    put("function", buildJsonObject {
                                        put("name", JsonPrimitive(tc.function.name))
                                        put("arguments", JsonPrimitive(tc.function.arguments))
                                    })
                                })
                            }
                        })
                    }
                })
                put("finish_reason", JsonPrimitive(resp.finishReason))
            })
        })
        put("usage", buildJsonObject {
            put("prompt_tokens", JsonPrimitive(resp.usage.promptTokens))
            put("completion_tokens", JsonPrimitive(resp.usage.completionTokens))
            put("total_tokens", JsonPrimitive(resp.usage.totalTokens))
        })
    }.toString()

    fun formatOpenAiSseEvent(id: String, model: String, event: UnifiedStreamEvent): String? = when (event) {
        is UnifiedStreamEvent.Delta -> {
            val chunk = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("object", JsonPrimitive("chat.completion.chunk"))
                put("created", JsonPrimitive(System.currentTimeMillis() / 1000L))
                put("model", JsonPrimitive(model))
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", JsonPrimitive(0))
                        put("delta", buildJsonObject {
                            event.contentDelta?.let { put("content", JsonPrimitive(it)) }
                            event.reasoningDelta?.let { put("reasoning_content", JsonPrimitive(it)) }
                            if (event.toolCallDeltas.isNotEmpty()) {
                                put("tool_calls", buildJsonArray {
                                    event.toolCallDeltas.forEach { d ->
                                        add(buildJsonObject {
                                            put("index", JsonPrimitive(d.index))
                                            d.id?.let { put("id", JsonPrimitive(it)) }
                                            put("type", JsonPrimitive("function"))
                                            put("function", buildJsonObject {
                                                d.name?.let { put("name", JsonPrimitive(it)) }
                                                d.argumentsDelta?.let { put("arguments", JsonPrimitive(it)) }
                                            })
                                        })
                                    }
                                })
                            }
                        })
                        if (event.finishReason != null) put("finish_reason", JsonPrimitive(event.finishReason))
                        else put("finish_reason", JsonNull)
                    })
                })
            }
            "data: $chunk\n\n"
        }
        is UnifiedStreamEvent.Usage -> {
            val chunk = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("object", JsonPrimitive("chat.completion.chunk"))
                put("created", JsonPrimitive(System.currentTimeMillis() / 1000L))
                put("model", JsonPrimitive(model))
                put("choices", buildJsonArray {})
                put("usage", buildJsonObject {
                    put("prompt_tokens", JsonPrimitive(event.usage.promptTokens))
                    put("completion_tokens", JsonPrimitive(event.usage.completionTokens))
                    put("total_tokens", JsonPrimitive(event.usage.totalTokens))
                })
            }
            "data: $chunk\n\n"
        }
        is UnifiedStreamEvent.Done -> "data: [DONE]\n\n"
        is UnifiedStreamEvent.Error -> "data: ${openAiErrorJson(event.message)}\n\ndata: [DONE]\n\n"
    }

    fun formatOpenAiModelsList(
        models: List<Pair<CatalogModel, ExecutionStatus>>,
        snapshot: RouterSnapshot,
        readyOnlyDefault: Boolean,
        requestedFilter: String?,
        includeRouterAliases: Boolean = true
    ): String {
        val filterNorm = requestedFilter?.trim()?.lowercase()
        val applyReadyFilter = when {
            filterNorm == "all" -> false
            filterNorm == "ready" -> true
            filterNorm == "needskey" || filterNorm == "exhausted" -> false
            else -> readyOnlyDefault
        }

        val filtered = models.filter { (_, status) ->
            when {
                filterNorm == "ready" || applyReadyFilter -> status == ExecutionStatus.READY
                filterNorm == "needskey" -> status == ExecutionStatus.NEEDS_KEY
                filterNorm == "exhausted" -> status == ExecutionStatus.EXHAUSTED
                else -> true
            }
        }

        return buildJsonObject {
            put("object", JsonPrimitive("list"))
            put("data", buildJsonArray {
                if (includeRouterAliases) {
                    val hasAnyReady = models.any { it.second == ExecutionStatus.READY }
                    if (!applyReadyFilter || hasAnyReady) {
                        listOf("auto", "fusion", "claude-sonnet-4-5", "claude-haiku-4-5").forEach { alias ->
                            add(buildJsonObject {
                                put("id", JsonPrimitive(alias))
                                put("object", JsonPrimitive("model"))
                                put("owned_by", JsonPrimitive("freellmrouter"))
                                put("execution_status", JsonPrimitive(if (hasAnyReady) "ready" else "exhausted"))
                            })
                        }
                        snapshot.profiles.keys.forEach { pName ->
                            add(buildJsonObject {
                                put("id", JsonPrimitive("auto:$pName"))
                                put("object", JsonPrimitive("model"))
                                put("owned_by", JsonPrimitive("freellmrouter"))
                                put("execution_status", JsonPrimitive(if (hasAnyReady) "ready" else "exhausted"))
                            })
                        }
                    }
                }
                filtered.forEach { (m, status) ->
                    add(buildJsonObject {
                        put("id", JsonPrimitive(m.id))
                        put("object", JsonPrimitive("model"))
                        put("owned_by", JsonPrimitive(m.platform.id))
                        put("modality", JsonPrimitive(m.modality.id))
                        put("execution_status", JsonPrimitive(status.wireName))
                    })
                }
            })
        }.toString()
    }

    // ---- Anthropic /v1/messages ----
    fun parseAnthropicRequest(bodyText: String): UnifiedChatRequest {
        val obj = json.parseToJsonElement(bodyText).jsonObject
        val model = obj["model"]?.jsonPrimitive?.content ?: "auto"
        val stream = obj["stream"]?.jsonPrimitive?.booleanOrNull ?: false
        val maxTokens = obj["max_tokens"]?.jsonPrimitive?.intOrNull ?: 4096

        val outMessages = mutableListOf<ChatMessage>()
        when (val sys = obj["system"]) {
            is JsonPrimitive -> outMessages += ChatMessage("system", sys.content)
            is JsonArray -> {
                val joined = sys.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }.joinToString("\n")
                if (joined.isNotBlank()) outMessages += ChatMessage("system", joined)
            }
            else -> {}
        }

        obj["messages"]?.jsonArray?.forEach { elem ->
            val mObj = elem.jsonObject
            val role = mObj["role"]?.jsonPrimitive?.content ?: "user"
            when (val content = mObj["content"]) {
                is JsonPrimitive -> outMessages += ChatMessage(role, content.content)
                is JsonArray -> {
                    val parts = mutableListOf<ContentPart>()
                    val toolCalls = mutableListOf<ToolCall>()
                    val toolResults = mutableListOf<ChatMessage>()
                    content.forEach { block ->
                        val b = block.jsonObject
                        when (b["type"]?.jsonPrimitive?.content) {
                            "text" -> b["text"]?.jsonPrimitive?.content?.let { parts += ContentPart.TextPart(it) }
                            "document" -> {
                                val src = b["source"]?.jsonObject
                                val data = src?.get("data")?.jsonPrimitive?.content
                                if (!data.isNullOrBlank()) parts += ContentPart.TextPart(data)
                            }
                            "image" -> {
                                val src = b["source"]?.jsonObject
                                val mediaType = src?.get("media_type")?.jsonPrimitive?.content ?: "image/png"
                                val data = src?.get("data")?.jsonPrimitive?.content
                                val url = src?.get("url")?.jsonPrimitive?.content ?: data?.let { "data:$mediaType;base64,$it" }
                                if (!url.isNullOrBlank()) parts += ContentPart.ImageUrlPart(url)
                            }
                            "tool_use" -> {
                                val id = b["id"]?.jsonPrimitive?.content ?: "toolu_1"
                                val name = b["name"]?.jsonPrimitive?.content ?: "tool"
                                val input = b["input"]?.toString() ?: "{}"
                                toolCalls += ToolCall(id = id, function = ToolCallFunction(name, input))
                            }
                            "tool_result" -> {
                                val id = b["tool_use_id"]?.jsonPrimitive?.content ?: "toolu_1"
                                val resText = when (val c = b["content"]) {
                                    is JsonPrimitive -> c.content
                                    is JsonArray -> c.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }.joinToString("\n")
                                    else -> c?.toString().orEmpty()
                                }
                                toolResults += ChatMessage(role = "tool", content = resText, toolCallId = id)
                            }
                        }
                    }
                    outMessages += toolResults
                    if (parts.isNotEmpty() || toolCalls.isNotEmpty()) {
                        outMessages += ChatMessage(
                            role = role,
                            content = parts.filterIsInstance<ContentPart.TextPart>().joinToString("\n").takeIf { it.isNotEmpty() && parts.none { p -> p is ContentPart.ImageUrlPart } },
                            parts = if (parts.any { it is ContentPart.ImageUrlPart }) parts else emptyList(),
                            toolCalls = toolCalls
                        )
                    }
                }
                else -> {}
            }
        }

        val tools = obj["tools"]?.jsonArray?.mapNotNull { t ->
            val tObj = t.jsonObject
            val name = tObj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            ToolDefinition(
                type = "function",
                function = ToolFunctionDef(
                    name = name,
                    description = tObj["description"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
                    parameters = tObj["input_schema"]
                )
            )
        }.orEmpty()

        return UnifiedChatRequest(
            model = model,
            messages = outMessages,
            stream = stream,
            temperature = obj["temperature"]?.jsonPrimitive?.doubleOrNull,
            maxTokens = maxTokens,
            topP = obj["top_p"]?.jsonPrimitive?.doubleOrNull,
            tools = tools
        )
    }

    fun formatAnthropicResponse(resp: UnifiedChatResponse): String = buildJsonObject {
        put("id", JsonPrimitive("msg_${resp.id}"))
        put("type", JsonPrimitive("message"))
        put("role", JsonPrimitive("assistant"))
        put("model", JsonPrimitive(resp.routedUpstreamModel))
        put("content", buildJsonArray {
            if (!resp.content.isNullOrEmpty()) {
                add(buildJsonObject {
                    put("type", JsonPrimitive("text"))
                    put("text", JsonPrimitive(resp.content))
                })
            }
            resp.toolCalls.forEach { tc ->
                val inputObj = runCatching { json.parseToJsonElement(tc.function.arguments) }.getOrElse { buildJsonObject {} }
                add(buildJsonObject {
                    put("type", JsonPrimitive("tool_use"))
                    put("id", JsonPrimitive(tc.id))
                    put("name", JsonPrimitive(tc.function.name))
                    put("input", inputObj)
                })
            }
        })
        put("stop_reason", JsonPrimitive(if (resp.toolCalls.isNotEmpty()) "tool_use" else "end_turn"))
        put("usage", buildJsonObject {
            put("input_tokens", JsonPrimitive(resp.usage.promptTokens))
            put("output_tokens", JsonPrimitive(resp.usage.completionTokens))
        })
    }.toString()

    // ---- Gemini /v1beta ----
    fun parseGeminiRequest(modelParam: String, bodyText: String, stream: Boolean): UnifiedChatRequest {
        val obj = json.parseToJsonElement(bodyText).jsonObject
        val outMessages = mutableListOf<ChatMessage>()
        obj["systemInstruction"]?.jsonObject?.get("parts")?.jsonArray
            ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }
            ?.joinToString("\n")?.takeIf { it.isNotBlank() }
            ?.let { outMessages += ChatMessage("system", it) }

        var gemCallSeq = 0
        val pendingIdsByName = mutableMapOf<String, ArrayDeque<String>>()
        obj["contents"]?.jsonArray?.forEach { elem ->
            val cObj = elem.jsonObject
            val role = when (cObj["role"].asNullableString()) {
                "model" -> "assistant"
                else -> "user"
            }
            val parts = mutableListOf<ContentPart>()
            val toolCalls = mutableListOf<ToolCall>()
            val toolResults = mutableListOf<ChatMessage>()
            cObj["parts"]?.jsonArray?.forEach { pElem ->
                val p = pElem.jsonObject
                p["text"].asNullableString()?.let { parts += ContentPart.TextPart(it) }
                p["inlineData"]?.jsonObject?.let { inline ->
                    val mime = inline["mimeType"].asNullableString() ?: "image/png"
                    val data = inline["data"].asNullableString().orEmpty()
                    if (data.isNotEmpty()) parts += ContentPart.ImageUrlPart("data:$mime;base64,$data")
                }
                p["functionCall"]?.jsonObject?.let { fc ->
                    val name = fc["name"].asNullableString() ?: "tool"
                    val args = fc["args"]?.toString() ?: "{}"
                    val id = "call_gem_${++gemCallSeq}"
                    pendingIdsByName.getOrPut(name) { ArrayDeque() }.addLast(id)
                    toolCalls += ToolCall(id, function = ToolCallFunction(name, args))
                }
                p["functionResponse"]?.jsonObject?.let { fr ->
                    val name = fr["name"].asNullableString() ?: "tool"
                    val resp = fr["response"]?.toString() ?: "{}"
                    val id = pendingIdsByName[name]?.removeFirstOrNull() ?: "call_gem_${++gemCallSeq}"
                    toolResults += ChatMessage(role = "tool", name = name, toolCallId = id, content = resp)
                }
            }
            outMessages += toolResults
            if (parts.isNotEmpty() || toolCalls.isNotEmpty()) {
                outMessages += ChatMessage(
                    role = role,
                    content = parts.filterIsInstance<ContentPart.TextPart>().joinToString("\n").takeIf { parts.none { x -> x is ContentPart.ImageUrlPart } },
                    parts = if (parts.any { it is ContentPart.ImageUrlPart }) parts else emptyList(),
                    toolCalls = toolCalls
                )
            }
        }

        val tools = mutableListOf<ToolDefinition>()
        obj["tools"]?.jsonArray?.forEach { tElem ->
            val tObj = tElem.jsonObject
            if (tObj.containsKey("googleSearch")) {
                tools += ToolDefinition(function = ToolFunctionDef("google_search"))
            }
            tObj["functionDeclarations"]?.jsonArray?.forEach { fd ->
                val f = fd.jsonObject
                val name = f["name"]?.jsonPrimitive?.content ?: return@forEach
                tools += ToolDefinition(
                    function = ToolFunctionDef(
                        name = name,
                        description = f["description"]?.jsonPrimitive?.content,
                        parameters = f["parameters"]
                    )
                )
            }
        }

        val gen = obj["generationConfig"]?.jsonObject
        return UnifiedChatRequest(
            model = modelParam,
            messages = outMessages,
            stream = stream,
            temperature = gen?.get("temperature")?.jsonPrimitive?.doubleOrNull,
            maxTokens = gen?.get("maxOutputTokens")?.jsonPrimitive?.intOrNull,
            topP = gen?.get("topP")?.jsonPrimitive?.doubleOrNull,
            tools = tools
        )
    }

    fun formatGeminiResponse(resp: UnifiedChatResponse): String = buildJsonObject {
        put("candidates", buildJsonArray {
            add(buildJsonObject {
                put("content", buildJsonObject {
                    put("role", JsonPrimitive("model"))
                    put("parts", buildJsonArray {
                        if (!resp.content.isNullOrEmpty()) {
                            add(buildJsonObject { put("text", JsonPrimitive(resp.content)) })
                        }
                        resp.toolCalls.forEach { tc ->
                            val argsObj = runCatching { json.parseToJsonElement(tc.function.arguments) }.getOrElse { buildJsonObject {} }
                            add(buildJsonObject {
                                put("functionCall", buildJsonObject {
                                    put("name", JsonPrimitive(tc.function.name))
                                    put("args", argsObj)
                                })
                            })
                        }
                    })
                })
                put("finishReason", JsonPrimitive("STOP"))
            })
        })
        put("usageMetadata", buildJsonObject {
            put("promptTokenCount", JsonPrimitive(resp.usage.promptTokens))
            put("candidatesTokenCount", JsonPrimitive(resp.usage.completionTokens))
            put("totalTokenCount", JsonPrimitive(resp.usage.totalTokens))
        })
    }.toString()

    fun formatGeminiSseEvent(event: UnifiedStreamEvent): String? = when (event) {
        is UnifiedStreamEvent.Delta -> {
            val chunk = buildJsonObject {
                put("candidates", buildJsonArray {
                    add(buildJsonObject {
                        put("content", buildJsonObject {
                            put("role", JsonPrimitive("model"))
                            put("parts", buildJsonArray {
                                event.contentDelta?.let { add(buildJsonObject { put("text", JsonPrimitive(it)) }) }
                                event.toolCallDeltas.forEach { d ->
                                    if (!d.name.isNullOrBlank()) {
                                        val argsObj = runCatching { json.parseToJsonElement(d.argumentsDelta ?: "{}") }.getOrElse { buildJsonObject {} }
                                        add(buildJsonObject {
                                            put("functionCall", buildJsonObject {
                                                put("name", JsonPrimitive(d.name))
                                                put("args", argsObj)
                                            })
                                        })
                                    }
                                }
                            })
                        })
                        if (event.finishReason != null) put("finishReason", JsonPrimitive("STOP"))
                    })
                })
            }
            "data: $chunk\n\n"
        }
        is UnifiedStreamEvent.Usage -> {
            val chunk = buildJsonObject {
                put("usageMetadata", buildJsonObject {
                    put("promptTokenCount", JsonPrimitive(event.usage.promptTokens))
                    put("candidatesTokenCount", JsonPrimitive(event.usage.completionTokens))
                    put("totalTokenCount", JsonPrimitive(event.usage.totalTokens))
                })
            }
            "data: $chunk\n\n"
        }
        is UnifiedStreamEvent.Done, is UnifiedStreamEvent.Error -> null
    }

    fun formatEmbeddingsResponse(res: EmbeddingResult): String = buildJsonObject {
        put("object", JsonPrimitive("list"))
        put("model", JsonPrimitive(res.model))
        put("data", buildJsonArray {
            res.vectors.forEachIndexed { idx, vec ->
                add(buildJsonObject {
                    put("object", JsonPrimitive("embedding"))
                    put("index", JsonPrimitive(idx))
                    put("embedding", buildJsonArray { vec.forEach { add(JsonPrimitive(it)) } })
                })
            }
        })
        put("usage", buildJsonObject {
            put("prompt_tokens", JsonPrimitive(res.usage.promptTokens))
            put("total_tokens", JsonPrimitive(res.usage.totalTokens))
        })
    }.toString()

    fun formatImagesResponse(res: ImageResult): String = buildJsonObject {
        put("created", JsonPrimitive(System.currentTimeMillis() / 1000L))
        put("data", buildJsonArray {
            res.items.forEach { item ->
                add(buildJsonObject {
                    item.url?.let { put("url", JsonPrimitive(it)) }
                    item.b64Json?.let { put("b64_json", JsonPrimitive(it)) }
                })
            }
        })
    }.toString()

    fun formatUsageJson(summary: AnalyticsSummary): String = buildJsonObject {
        put("total_requests", JsonPrimitive(summary.totalRequests))
        put("success_count", JsonPrimitive(summary.successCount))
        put("prompt_tokens", JsonPrimitive(summary.promptTokens))
        put("completion_tokens", JsonPrimitive(summary.completionTokens))
        put("saved_tokens", JsonPrimitive(summary.savedTokens))
        put("avg_ttft_ms", JsonPrimitive(summary.avgTtftMs))
        put("avg_total_ms", JsonPrimitive(summary.avgTotalMs))
    }.toString()

    fun openApiSpecJson(): String = """
        {
          "openapi": "3.1.0",
          "info": { "title": "FreeLLMRouter Android API", "version": "1.0.0" },
          "paths": {
            "/v1/models": { "get": { "summary": "List catalog models and execution_status" } },
            "/v1/chat/completions": { "post": { "summary": "OpenAI chat completions (auto, auto:*, fusion, pinned)" } },
            "/v1/embeddings": { "post": { "summary": "Family-locked embeddings" } },
            "/v1/images/generations": { "post": { "summary": "Image generation" } },
            "/v1/audio/speech": { "post": { "summary": "Text-to-speech" } },
            "/v1/audio/transcriptions": { "post": { "summary": "Speech-to-text transcription" } },
            "/v1/messages": { "post": { "summary": "Anthropic Messages API surface" } },
            "/v1beta/models/{model}:generateContent": { "post": { "summary": "Gemini native API surface" } },
            "/v1/usage": { "get": { "summary": "Rolling 24h usage summary" } }
          }
        }
    """.trimIndent()

    fun docsHtml(): String = """
        <!doctype html>
        <html><head><meta charset="utf-8"><title>FreeLLMRouter API Docs</title>
        <style>body{font-family:system-ui,sans-serif;max-width:760px;margin:32px auto;padding:0 16px;background:#0f172a;color:#e2e8f0}code{background:#1e293b;padding:2px 6px;border-radius:4px}</style>
        </head><body>
        <h1>FreeLLMRouter Local API</h1>
        <p>OpenAI, Anthropic, and Gemini compatible gateway running on Android.</p>
        <ul>
          <li><code>GET /v1/models</code></li>
          <li><code>POST /v1/chat/completions</code></li>
          <li><code>POST /v1/embeddings</code></li>
          <li><code>POST /v1/images/generations</code></li>
          <li><code>POST /v1/audio/speech</code> / <code>POST /v1/audio/transcriptions</code></li>
          <li><code>POST /v1/messages</code> (Anthropic)</li>
          <li><code>POST /v1beta/models/{model}:generateContent</code> (Gemini)</li>
          <li><code>GET /v1/openapi.json</code></li>
        </ul>
        </body></html>
    """.trimIndent()
}
