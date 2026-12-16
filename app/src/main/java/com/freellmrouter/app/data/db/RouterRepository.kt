package com.freellmrouter.app.data.db

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.freellmrouter.app.data.crypto.BackupKeyEntry
import com.freellmrouter.app.data.crypto.BackupPayload
import com.freellmrouter.app.data.crypto.KeyValidator
import com.freellmrouter.app.data.crypto.SecretCipher
import com.freellmrouter.app.data.crypto.TokenHasher
import com.freellmrouter.app.data.crypto.VaultBackupCodec
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.KeyRecord
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class ProfileSummary(
    val name: String,
    val displayName: String,
    val isActive: Boolean,
    val modelIds: List<String>
)

data class ServerTokenInfo(
    val id: Long,
    val label: String,
    val prefix: String,
    val rawToken: String?,
    val createdAt: Long,
    val revokedAt: Long?
)

data class RequestLogRow(
    val id: Long,
    val createdAt: Long,
    val endpoint: String,
    val requestedModel: String,
    val routedVia: String?,
    val statusCode: Int,
    val ttftMs: Long,
    val totalMs: Long,
    val promptTokens: Int,
    val completionTokens: Int,
    val savedTokens: Int,
    val cacheHit: Boolean,
    val compressed: Boolean,
    val errorSummary: String?
)

data class AnalyticsSummary(
    val totalRequests: Int,
    val successCount: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val savedTokens: Long,
    val avgTtftMs: Long,
    val avgTotalMs: Long,
    val byProvider: Map<String, Int>
)

data class ConversationRow(
    val id: String,
    val title: String,
    val modelId: String,
    val createdAt: Long,
    val updatedAt: Long
)

@Serializable
data class StoredChatMessage(
    val id: Long = 0,
    val conversationId: String,
    val role: String,
    val content: String,
    val imageBase64: String? = null,
    val routedVia: String? = null,
    val latencyMs: Long? = null,
    val createdAt: Long = 0
)

data class CooldownRecord(
    val keyId: Long,
    val modelId: String,
    val expiresAt: Long,
    val consecutiveFailures: Int,
    val ewmaTtftMs: Double,
    val ewmaTotalMs: Double,
    val successCount: Int,
    val failureCount: Int
)

data class LedgerEntry(
    val keyId: Long,
    val modelId: String,
    val windowType: String,
    val windowKey: String,
    val requestCount: Int,
    val tokenCount: Int
)

data class RouterSnapshot(
    val models: List<CatalogModel>,
    val keys: List<KeyRecord>,
    val profiles: Map<String, List<String>>,
    val activeProfile: String,
    val aliases: Map<String, String>,
    val settings: Map<String, String>
)

class RouterRepository(
    private val dbHelper: SQLiteOpenHelper,
    private val cipher: SecretCipher
) {
    private val db: SQLiteDatabase get() = dbHelper.writableDatabase

    fun listKeys(): List<KeyRecord> {
        val list = mutableListOf<KeyRecord>()
        db.rawQuery(
            "SELECT id, platform, label, encrypted_key, key_hint, base_url, enabled, status, last_checked_at, last_error, is_keyless_sentinel FROM keys ORDER BY is_keyless_sentinel DESC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val p = Platform.fromId(c.getString(1)) ?: continue
                list += KeyRecord(
                    id = c.getLong(0),
                    platform = p,
                    label = c.getString(2),
                    encryptedKey = c.getString(3),
                    keyHint = c.getString(4),
                    baseUrl = c.getString(5),
                    enabled = c.getInt(6) == 1,
                    status = KeyStatus.fromId(c.getString(7)),
                    lastCheckedAt = if (c.isNull(8)) null else c.getLong(8),
                    lastError = c.getString(9),
                    isKeylessSentinel = c.getInt(10) == 1
                )
            }
        }
        return list
    }

    fun decryptKey(key: KeyRecord): String {
        if (key.isKeylessSentinel || key.encryptedKey.isEmpty()) return ""
        return cipher.decrypt(key.encryptedKey)
    }

    fun addKey(
        platform: Platform,
        label: String,
        rawApiKey: String,
        baseUrl: String? = null
    ): Long {
        val cleanedKey = rawApiKey.trim()
        KeyValidator.validateKeyForPlatform(platform, cleanedKey)?.let { throw IllegalArgumentException(it) }
        if (platform == Platform.CUSTOM) {
            val url = baseUrl?.trim().orEmpty()
            KeyValidator.validateCustomBaseUrl(url)?.let { throw IllegalArgumentException(it) }
        }
        val encrypted = if (cleanedKey.isEmpty()) "" else cipher.encrypt(cleanedKey)
        val hint = if (cleanedKey.isEmpty()) "free" else TokenHasher.maskHint(cleanedKey)
        return db.insert("keys", null, ContentValues().apply {
            put("platform", platform.id)
            put("label", label.trim().ifEmpty { platform.displayName })
            put("encrypted_key", encrypted)
            put("key_hint", hint)
            put("base_url", baseUrl?.trim()?.takeIf { it.isNotEmpty() })
            put("enabled", 1)
            put("status", KeyStatus.UNKNOWN.id)
            put("is_keyless_sentinel", if (cleanedKey.isEmpty()) 1 else 0)
        })
    }

    fun setKeyEnabled(keyId: Long, enabled: Boolean) {
        db.update("keys", ContentValues().apply { put("enabled", if (enabled) 1 else 0) }, "id = ?", arrayOf(keyId.toString()))
    }

    fun updateKeyHealth(keyId: Long, status: KeyStatus, error: String?) {
        db.update("keys", ContentValues().apply {
            put("status", status.id)
            put("last_checked_at", System.currentTimeMillis())
            if (error == null) putNull("last_error") else put("last_error", error.take(300))
        }, "id = ?", arrayOf(keyId.toString()))
    }

    fun updateKeyBaseUrl(keyId: Long, baseUrl: String?) {
        db.update("keys", ContentValues().apply {
            if (baseUrl.isNullOrBlank()) putNull("base_url") else put("base_url", baseUrl.trim())
        }, "id = ?", arrayOf(keyId.toString()))
    }

    fun deleteKey(keyId: Long) {
        db.delete("keys", "id = ? AND is_keyless_sentinel = 0", arrayOf(keyId.toString()))
    }

    fun listModels(): List<CatalogModel> {
        val list = mutableListOf<CatalogModel>()
        db.rawQuery(
            "SELECT id, platform, upstream_model_id, display_name, unified_group, modality, embedding_family, embedding_dimensions, context_length, supports_vision, supports_tools, supports_reasoning, intelligence_tier, rpm_limit, rpd_limit, tpm_limit, tpd_limit, enabled, is_keyless FROM models ORDER BY is_keyless DESC, intelligence_tier DESC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val p = Platform.fromId(c.getString(1)) ?: continue
                val m = Modality.fromId(c.getString(5)) ?: continue
                list += CatalogModel(
                    id = c.getString(0),
                    platform = p,
                    upstreamModelId = c.getString(2),
                    displayName = c.getString(3),
                    unifiedGroup = c.getString(4),
                    modality = m,
                    embeddingFamily = c.getString(6),
                    embeddingDimensions = if (c.isNull(7)) null else c.getInt(7),
                    contextLength = c.getInt(8),
                    supportsVision = c.getInt(9) == 1,
                    supportsTools = c.getInt(10) == 1,
                    supportsReasoning = c.getInt(11) == 1,
                    intelligenceTier = c.getInt(12),
                    rpmLimit = if (c.isNull(13)) null else c.getInt(13),
                    rpdLimit = if (c.isNull(14)) null else c.getInt(14),
                    tpmLimit = if (c.isNull(15)) null else c.getInt(15),
                    tpdLimit = if (c.isNull(16)) null else c.getInt(16),
                    enabled = c.getInt(17) == 1,
                    isKeyless = c.getInt(18) == 1
                )
            }
        }
        return list
    }

    fun setModelEnabled(modelId: String, enabled: Boolean) {
        db.update("models", ContentValues().apply { put("enabled", if (enabled) 1 else 0) }, "id = ?", arrayOf(modelId))
    }

    fun upsertModels(models: List<CatalogModel>) {
        db.beginTransaction()
        try {
            models.forEach { m ->
                RouterDbHelper.insertModel(db, m)
                if (m.modality == Modality.CHAT) {
                    db.insertWithOnConflict("profile_items", null, ContentValues().apply {
                        put("profile_name", "default")
                        put("model_id", m.id)
                        put("priority", 999)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listProfiles(): List<ProfileSummary> {
        val headers = mutableListOf<Triple<String, String, Boolean>>()
        db.rawQuery("SELECT name, display_name, is_active FROM profiles ORDER BY is_active DESC, name ASC", null).use { c ->
            while (c.moveToNext()) {
                headers += Triple(c.getString(0), c.getString(1), c.getInt(2) == 1)
            }
        }
        return headers.map { (name, display, active) ->
            val ids = mutableListOf<String>()
            db.rawQuery("SELECT model_id FROM profile_items WHERE profile_name = ? ORDER BY priority ASC", arrayOf(name)).use { ic ->
                while (ic.moveToNext()) ids += ic.getString(0)
            }
            ProfileSummary(name, display, active, ids)
        }
    }

    fun setActiveProfile(name: String) {
        db.beginTransaction()
        try {
            db.update("profiles", ContentValues().apply { put("is_active", 0) }, null, null)
            db.update("profiles", ContentValues().apply { put("is_active", 1) }, "name = ?", arrayOf(name))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun createOrUpdateProfileChain(name: String, displayName: String, modelIds: List<String>) {
        val cleanName = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-")
        require(cleanName.isNotEmpty()) { "Profile name cannot be blank" }
        db.beginTransaction()
        try {
            db.insertWithOnConflict("profiles", null, ContentValues().apply {
                put("name", cleanName)
                put("display_name", displayName.trim().ifEmpty { cleanName })
                put("is_active", 0)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.delete("profile_items", "profile_name = ?", arrayOf(cleanName))
            modelIds.distinct().forEachIndexed { idx, modelId ->
                db.insert("profile_items", null, ContentValues().apply {
                    put("profile_name", cleanName)
                    put("model_id", modelId)
                    put("priority", idx)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAliases(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        db.rawQuery("SELECT alias_pattern, target_model FROM model_aliases", null).use { c ->
            while (c.moveToNext()) map[c.getString(0)] = c.getString(1)
        }
        return map
    }

    fun setAlias(pattern: String, targetModel: String) {
        db.insertWithOnConflict("model_aliases", null, ContentValues().apply {
            put("alias_pattern", pattern)
            put("target_model", targetModel)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getSettings(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        db.rawQuery("SELECT k, v FROM settings", null).use { c ->
            while (c.moveToNext()) map[c.getString(0)] = c.getString(1)
        }
        return map
    }

    fun setSetting(key: String, value: String) {
        db.insertWithOnConflict("settings", null, ContentValues().apply {
            put("k", key)
            put("v", value)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listServerTokens(): List<ServerTokenInfo> {
        val out = mutableListOf<ServerTokenInfo>()
        db.rawQuery(
            "SELECT id, label, token_prefix, encrypted_token, created_at, revoked_at FROM server_tokens ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val enc = c.getString(3)
                val decrypted = if (!enc.isNullOrEmpty()) runCatching { cipher.decrypt(enc) }.getOrNull() else null
                out += ServerTokenInfo(
                    id = c.getLong(0),
                    label = c.getString(1),
                    prefix = c.getString(2),
                    rawToken = decrypted,
                    createdAt = c.getLong(4),
                    revokedAt = if (c.isNull(5)) null else c.getLong(5)
                )
            }
        }
        return out
    }

    fun createServerToken(label: String): String {
        val raw = TokenHasher.generateUnifiedToken()
        db.insert("server_tokens", null, ContentValues().apply {
            put("label", label.trim().ifEmpty { "Client Key" })
            put("token_hash", TokenHasher.sha256Hex(raw))
            put("token_prefix", "freellmapi-••••${TokenHasher.maskHint(raw)}")
            put("encrypted_token", cipher.encrypt(raw))
            put("created_at", System.currentTimeMillis())
        })
        return raw
    }

    fun revokeServerToken(id: Long) {
        db.update("server_tokens", ContentValues().apply {
            put("revoked_at", System.currentTimeMillis())
        }, "id = ?", arrayOf(id.toString()))
    }

    fun isValidServerToken(rawToken: String?): Boolean {
        val cleaned = rawToken?.trim().orEmpty()
        if (cleaned.isEmpty()) return false
        val hash = TokenHasher.sha256Hex(cleaned)
        db.rawQuery(
            "SELECT 1 FROM server_tokens WHERE token_hash = ? AND revoked_at IS NULL LIMIT 1",
            arrayOf(hash)
        ).use { c ->
            return c.moveToFirst()
        }
    }

    fun snapshot(): RouterSnapshot {
        val profiles = listProfiles()
        val active = profiles.firstOrNull { it.isActive }?.name ?: "default"
        return RouterSnapshot(
            models = listModels(),
            keys = listKeys(),
            profiles = profiles.associate { it.name to it.modelIds },
            activeProfile = active,
            aliases = getAliases(),
            settings = getSettings()
        )
    }

    fun loadLedger(): List<LedgerEntry> {
        val out = mutableListOf<LedgerEntry>()
        db.rawQuery("SELECT key_id, model_id, window_type, window_key, request_count, token_count FROM rate_ledger", null).use { c ->
            while (c.moveToNext()) {
                out += LedgerEntry(
                    keyId = c.getLong(0),
                    modelId = c.getString(1),
                    windowType = c.getString(2),
                    windowKey = c.getString(3),
                    requestCount = c.getInt(4),
                    tokenCount = c.getInt(5)
                )
            }
        }
        return out
    }

    fun upsertLedger(entry: LedgerEntry) {
        db.insertWithOnConflict("rate_ledger", null, ContentValues().apply {
            put("key_id", entry.keyId)
            put("model_id", entry.modelId)
            put("window_type", entry.windowType)
            put("window_key", entry.windowKey)
            put("request_count", entry.requestCount)
            put("token_count", entry.tokenCount)
            put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadCooldowns(): List<CooldownRecord> {
        val out = mutableListOf<CooldownRecord>()
        db.rawQuery(
            "SELECT key_id, model_id, expires_at, consecutive_failures, ewma_ttft_ms, ewma_total_ms, success_count, failure_count FROM cooldowns",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out += CooldownRecord(
                    keyId = c.getLong(0),
                    modelId = c.getString(1),
                    expiresAt = c.getLong(2),
                    consecutiveFailures = c.getInt(3),
                    ewmaTtftMs = c.getDouble(4),
                    ewmaTotalMs = c.getDouble(5),
                    successCount = c.getInt(6),
                    failureCount = c.getInt(7)
                )
            }
        }
        return out
    }

    fun upsertCooldown(rec: CooldownRecord) {
        db.insertWithOnConflict("cooldowns", null, ContentValues().apply {
            put("key_id", rec.keyId)
            put("model_id", rec.modelId)
            put("expires_at", rec.expiresAt)
            put("consecutive_failures", rec.consecutiveFailures)
            put("ewma_ttft_ms", rec.ewmaTtftMs)
            put("ewma_total_ms", rec.ewmaTotalMs)
            put("success_count", rec.successCount)
            put("failure_count", rec.failureCount)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun insertRequestLog(
        endpoint: String,
        requestedModel: String,
        routedVia: String?,
        statusCode: Int,
        ttftMs: Long,
        totalMs: Long,
        promptTokens: Int,
        completionTokens: Int,
        savedTokens: Int = 0,
        cacheHit: Boolean = false,
        compressed: Boolean = false,
        errorSummary: String? = null
    ) {
        db.insert("request_logs", null, ContentValues().apply {
            put("created_at", System.currentTimeMillis())
            put("endpoint", endpoint)
            put("requested_model", requestedModel)
            put("routed_via", routedVia)
            put("status_code", statusCode)
            put("ttft_ms", ttftMs)
            put("total_ms", totalMs)
            put("prompt_tokens", promptTokens)
            put("completion_tokens", completionTokens)
            put("saved_tokens", savedTokens)
            put("cache_hit", if (cacheHit) 1 else 0)
            put("compressed", if (compressed) 1 else 0)
            put("error_summary", errorSummary?.take(300))
        })
    }

    fun recentLogs(limit: Int = 100): List<RequestLogRow> {
        val out = mutableListOf<RequestLogRow>()
        db.rawQuery(
            "SELECT id, created_at, endpoint, requested_model, routed_via, status_code, ttft_ms, total_ms, prompt_tokens, completion_tokens, saved_tokens, cache_hit, compressed, error_summary FROM request_logs ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += RequestLogRow(
                    id = c.getLong(0),
                    createdAt = c.getLong(1),
                    endpoint = c.getString(2),
                    requestedModel = c.getString(3),
                    routedVia = c.getString(4),
                    statusCode = c.getInt(5),
                    ttftMs = c.getLong(6),
                    totalMs = c.getLong(7),
                    promptTokens = c.getInt(8),
                    completionTokens = c.getInt(9),
                    savedTokens = c.getInt(10),
                    cacheHit = c.getInt(11) == 1,
                    compressed = c.getInt(12) == 1,
                    errorSummary = c.getString(13)
                )
            }
        }
        return out
    }

    fun analyticsSummary(windowMs: Long): AnalyticsSummary {
        val since = System.currentTimeMillis() - windowMs
        var total = 0
        var ok = 0
        var pTok = 0L
        var cTok = 0L
        var saved = 0L
        var ttftSum = 0L
        var latSum = 0L
        val byProvider = mutableMapOf<String, Int>()
        db.rawQuery(
            "SELECT routed_via, status_code, ttft_ms, total_ms, prompt_tokens, completion_tokens, saved_tokens FROM request_logs WHERE created_at >= ?",
            arrayOf(since.toString())
        ).use { c ->
            while (c.moveToNext()) {
                total++
                val routed = c.getString(0)
                val status = c.getInt(1)
                if (status in 200..299) ok++
                ttftSum += c.getLong(2)
                latSum += c.getLong(3)
                pTok += c.getInt(4)
                cTok += c.getInt(5)
                saved += c.getInt(6)
                val prov = routed?.substringBefore('/') ?: "unrouted"
                byProvider[prov] = (byProvider[prov] ?: 0) + 1
            }
        }
        return AnalyticsSummary(
            totalRequests = total,
            successCount = ok,
            promptTokens = pTok,
            completionTokens = cTok,
            savedTokens = saved,
            avgTtftMs = if (total == 0) 0 else ttftSum / total,
            avgTotalMs = if (total == 0) 0 else latSum / total,
            byProvider = byProvider
        )
    }

    fun listConversations(): List<ConversationRow> {
        val out = mutableListOf<ConversationRow>()
        db.rawQuery("SELECT id, title, model_id, created_at, updated_at FROM conversations ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                out += ConversationRow(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4))
            }
        }
        return out
    }

    fun ensureConversation(id: String, title: String, modelId: String) {
        val now = System.currentTimeMillis()
        db.insertWithOnConflict("conversations", null, ContentValues().apply {
            put("id", id)
            put("title", title.take(80))
            put("model_id", modelId)
            put("created_at", now)
            put("updated_at", now)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        db.update("conversations", ContentValues().apply {
            put("updated_at", now)
            put("model_id", modelId)
        }, "id = ?", arrayOf(id))
    }

    fun listMessages(conversationId: String): List<StoredChatMessage> {
        val out = mutableListOf<StoredChatMessage>()
        db.rawQuery(
            "SELECT id, conversation_id, role, content, image_base64, routed_via, latency_ms, created_at FROM messages WHERE conversation_id = ? ORDER BY id ASC",
            arrayOf(conversationId)
        ).use { c ->
            while (c.moveToNext()) {
                out += StoredChatMessage(
                    id = c.getLong(0),
                    conversationId = c.getString(1),
                    role = c.getString(2),
                    content = c.getString(3),
                    imageBase64 = c.getString(4),
                    routedVia = c.getString(5),
                    latencyMs = if (c.isNull(6)) null else c.getLong(6),
                    createdAt = c.getLong(7)
                )
            }
        }
        return out
    }

    fun appendMessage(msg: StoredChatMessage): Long {
        val now = if (msg.createdAt > 0) msg.createdAt else System.currentTimeMillis()
        db.update("conversations", ContentValues().apply { put("updated_at", now) }, "id = ?", arrayOf(msg.conversationId))
        return db.insert("messages", null, ContentValues().apply {
            put("conversation_id", msg.conversationId)
            put("role", msg.role)
            put("content", msg.content)
            put("image_base64", msg.imageBase64)
            put("routed_via", msg.routedVia)
            if (msg.latencyMs != null) put("latency_ms", msg.latencyMs) else putNull("latency_ms")
            put("created_at", now)
        })
    }

    fun deleteMessagesFrom(conversationId: String, minMessageId: Long) {
        db.delete("messages", "conversation_id = ? AND id >= ?", arrayOf(conversationId, minMessageId.toString()))
    }

    fun deleteConversation(conversationId: String) {
        db.delete("conversations", "id = ?", arrayOf(conversationId))
    }

    fun exportEncryptedBackup(passphrase: String): String {
        val keys = listKeys().filter { !it.isKeylessSentinel }.mapNotNull { k ->
            val raw = runCatching { decryptKey(k) }.getOrNull() ?: return@mapNotNull null
            BackupKeyEntry(k.platform.id, k.label, raw, k.baseUrl, k.enabled)
        }
        val payload = BackupPayload(
            exportedAtMs = System.currentTimeMillis(),
            keys = keys,
            aliases = getAliases(),
            settings = getSettings()
        )
        return VaultBackupCodec.exportEncrypted(passphrase, payload)
    }

    fun importEncryptedBackup(passphrase: String, blob: String): Int {
        val payload = VaultBackupCodec.importEncrypted(passphrase, blob)
        var imported = 0
        payload.keys.forEach { entry ->
            val p = Platform.fromId(entry.platform) ?: return@forEach
            val id = addKey(p, entry.label, entry.apiKey, entry.baseUrl)
            if (!entry.enabled) setKeyEnabled(id, false)
            imported++
        }
        payload.aliases.forEach { (k, v) -> setAlias(k, v) }
        payload.settings.forEach { (k, v) -> setSetting(k, v) }
        return imported
    }

    companion object {
        private val prettyJson = Json { prettyPrint = true }

        fun exportChatMarkdown(title: String, messages: List<StoredChatMessage>): String = buildString {
            appendLine("# $title")
            appendLine()
            messages.forEach { msg ->
                val meta = buildList {
                    msg.routedVia?.let { add(it) }
                    msg.latencyMs?.let { add("${it}ms") }
                }.joinToString(" · ")
                val header = if (meta.isNotEmpty()) "## ${msg.role.uppercase()} ($meta)" else "## ${msg.role.uppercase()}"
                appendLine(header)
                appendLine()
                appendLine(msg.content)
                appendLine()
            }
        }

        fun exportChatJson(messages: List<StoredChatMessage>): String = prettyJson.encodeToString(messages)
    }
}
