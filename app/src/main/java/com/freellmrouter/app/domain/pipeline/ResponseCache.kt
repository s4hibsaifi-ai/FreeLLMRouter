package com.freellmrouter.app.domain.pipeline

import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import java.security.MessageDigest

data class CachedStream(
    val routedVia: String,
    val events: List<UnifiedStreamEvent>
)

private data class CacheSlot<T>(
    val value: T,
    val expiresAtMs: Long
)

class ResponseCache(
    private val maxEntries: Int = 128,
    private val ttlMs: Long = 3_600_000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val syncMap = object : LinkedHashMap<String, CacheSlot<UnifiedChatResponse>>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheSlot<UnifiedChatResponse>>?): Boolean =
            size > maxEntries
    }
    private val streamMap = object : LinkedHashMap<String, CacheSlot<CachedStream>>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheSlot<CachedStream>>?): Boolean =
            size > maxEntries
    }

    fun cacheKey(request: UnifiedChatRequest, compressionMode: CompressionMode): String {
        val canonical = buildString {
            append("m=").append(request.model)
            append("|s=").append(request.stream)
            append("|c=").append(compressionMode.wireName)
            append("|t=").append(request.temperature ?: "null")
            append("|mt=").append(request.maxTokens ?: "null")
            append("|tp=").append(request.topP ?: "null")
            append("|sd=").append(request.seed ?: "null")
            append("|rf=").append(request.responseFormat?.toString() ?: "null")
            append("|tl=").append(request.tools.joinToString(",") { it.function.name })
            request.messages.forEach { msg ->
                append("|").append(msg.role).append(":").append(msg.content.orEmpty())
                msg.parts.forEach { append("#").append(it.toString()) }
                msg.toolCalls.forEach { append("$").append(it.function.name).append(it.function.arguments) }
                msg.toolCallId?.let { append("@").append(it) }
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun getResponse(key: String): UnifiedChatResponse? = synchronized(lock) {
        val slot = syncMap[key] ?: return null
        if (slot.expiresAtMs <= clock()) {
            syncMap.remove(key)
            return null
        }
        slot.value.copy(cacheHit = true, ttftMs = 0, totalMs = 0)
    }

    fun putResponse(key: String, response: UnifiedChatResponse) = synchronized(lock) {
        syncMap[key] = CacheSlot(response, clock() + ttlMs)
    }

    fun getStream(key: String): CachedStream? = synchronized(lock) {
        val slot = streamMap[key] ?: return null
        if (slot.expiresAtMs <= clock()) {
            streamMap.remove(key)
            return null
        }
        slot.value
    }

    fun putStream(key: String, routedVia: String, events: List<UnifiedStreamEvent>) = synchronized(lock) {
        streamMap[key] = CacheSlot(CachedStream(routedVia, events), clock() + ttlMs)
    }
}
