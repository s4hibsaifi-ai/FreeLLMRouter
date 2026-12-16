package com.freellmrouter.app.data.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.freellmrouter.app.data.catalog.CatalogLoader
import com.freellmrouter.app.data.crypto.SecretCipher
import com.freellmrouter.app.data.crypto.TokenHasher
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform

class RouterDbHelper(
    private val appContext: Context,
    private val cipher: SecretCipher,
    dbName: String = "freellmrouter.db"
) : SQLiteOpenHelper(appContext, dbName, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE keys (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                platform TEXT NOT NULL,
                label TEXT NOT NULL,
                encrypted_key TEXT NOT NULL,
                key_hint TEXT NOT NULL,
                base_url TEXT,
                enabled INTEGER NOT NULL DEFAULT 1,
                status TEXT NOT NULL DEFAULT 'unknown',
                last_checked_at INTEGER,
                last_error TEXT,
                is_keyless_sentinel INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE models (
                id TEXT PRIMARY KEY,
                platform TEXT NOT NULL,
                upstream_model_id TEXT NOT NULL,
                display_name TEXT NOT NULL,
                unified_group TEXT,
                modality TEXT NOT NULL,
                embedding_family TEXT,
                embedding_dimensions INTEGER,
                context_length INTEGER NOT NULL,
                supports_vision INTEGER NOT NULL DEFAULT 0,
                supports_tools INTEGER NOT NULL DEFAULT 0,
                supports_reasoning INTEGER NOT NULL DEFAULT 0,
                intelligence_tier INTEGER NOT NULL DEFAULT 5,
                rpm_limit INTEGER,
                rpd_limit INTEGER,
                tpm_limit INTEGER,
                tpd_limit INTEGER,
                enabled INTEGER NOT NULL DEFAULT 1,
                is_keyless INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE model_aliases (
                alias_pattern TEXT PRIMARY KEY,
                target_model TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE profiles (
                name TEXT PRIMARY KEY,
                display_name TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE profile_items (
                profile_name TEXT NOT NULL,
                model_id TEXT NOT NULL,
                priority INTEGER NOT NULL,
                PRIMARY KEY (profile_name, model_id),
                FOREIGN KEY (profile_name) REFERENCES profiles(name) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE rate_ledger (
                key_id INTEGER NOT NULL,
                model_id TEXT NOT NULL,
                window_type TEXT NOT NULL,
                window_key TEXT NOT NULL,
                request_count INTEGER NOT NULL DEFAULT 0,
                token_count INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (key_id, model_id, window_type, window_key)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE cooldowns (
                key_id INTEGER NOT NULL,
                model_id TEXT NOT NULL,
                expires_at INTEGER NOT NULL,
                consecutive_failures INTEGER NOT NULL DEFAULT 0,
                ewma_ttft_ms REAL NOT NULL DEFAULT 800.0,
                ewma_total_ms REAL NOT NULL DEFAULT 1500.0,
                success_count INTEGER NOT NULL DEFAULT 0,
                failure_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (key_id, model_id)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE request_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                endpoint TEXT NOT NULL,
                requested_model TEXT NOT NULL,
                routed_via TEXT,
                status_code INTEGER NOT NULL,
                ttft_ms INTEGER NOT NULL,
                total_ms INTEGER NOT NULL,
                prompt_tokens INTEGER NOT NULL,
                completion_tokens INTEGER NOT NULL,
                saved_tokens INTEGER NOT NULL DEFAULT 0,
                cache_hit INTEGER NOT NULL DEFAULT 0,
                compressed INTEGER NOT NULL DEFAULT 0,
                error_summary TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_request_logs_created_at ON request_logs(created_at DESC)")
        db.execSQL(
            """
            CREATE TABLE conversations (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                model_id TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                image_base64 TEXT,
                routed_via TEXT,
                latency_ms INTEGER,
                created_at INTEGER NOT NULL,
                FOREIGN KEY (conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE server_tokens (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                label TEXT NOT NULL,
                token_hash TEXT NOT NULL UNIQUE,
                token_prefix TEXT NOT NULL,
                encrypted_token TEXT,
                created_at INTEGER NOT NULL,
                revoked_at INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE settings (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )

        seedDefaults(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Fresh schema version 1
    }

    private fun seedDefaults(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        // Keyless sentinel rows so Kilo, OVH, and AI Horde work out of the box
        listOf(
            Platform.KILO to "Kilo Gateway (Keyless)",
            Platform.OVH to "OVH AI Endpoints (Keyless)",
            Platform.AIHORDE to "AI Horde (Anonymous)"
        ).forEach { (platform, label) ->
            val cv = ContentValues().apply {
                put("platform", platform.id)
                put("label", label)
                put("encrypted_key", "")
                put("key_hint", "free")
                putNull("base_url")
                put("enabled", 1)
                put("status", "healthy")
                put("is_keyless_sentinel", 1)
            }
            db.insert("keys", null, cv)
        }

        val catalogModels = runCatching {
            appContext.assets.open("catalog.json").bufferedReader().use {
                CatalogLoader.parseAppCatalog(it.readText())
            }
        }.getOrDefault(emptyList())

        catalogModels.forEach { m -> insertModel(db, m) }

        // Seed default profiles
        val profiles = listOf(
            Triple("default", "Default Auto Chain", 1),
            Triple("coding", "Coding & Tools Chain", 0),
            Triple("vision", "Vision Chain", 0)
        )
        profiles.forEach { (name, display, active) ->
            val cv = ContentValues().apply {
                put("name", name)
                put("display_name", display)
                put("is_active", active)
            }
            db.insert("profiles", null, cv)
        }

        val chatModels = catalogModels.filter { it.modality == Modality.CHAT }
            .sortedWith(compareByDescending<CatalogModel> { it.isKeyless }.thenByDescending { it.intelligenceTier })
        chatModels.forEachIndexed { idx, m ->
            insertProfileItem(db, "default", m.id, idx)
        }
        chatModels.sortedWith(compareByDescending<CatalogModel> { it.supportsTools }.thenByDescending { it.intelligenceTier })
            .forEachIndexed { idx, m ->
                insertProfileItem(db, "coding", m.id, idx)
            }
        chatModels.filter { it.supportsVision }
            .sortedByDescending { it.intelligenceTier }
            .forEachIndexed { idx, m ->
                insertProfileItem(db, "vision", m.id, idx)
            }

        // Default aliases and settings
        mapOf(
            "claude-*" to "auto",
            "gemini-*" to "auto",
            "embedding_default" to "Qwen3-Embedding-8B"
        ).forEach { (k, v) ->
            db.insert("model_aliases", null, ContentValues().apply {
                put("alias_pattern", k)
                put("target_model", v)
            })
        }

        mapOf(
            "server_host" to "127.0.0.1",
            "server_port" to "3001",
            "routing_strategy" to "balanced",
            "compression_mode" to "off",
            "cache_enabled" to "false",
            "ready_models_only" to "false",
            "fusion_panel_size" to "3",
            "fusion_judge_budget_ms" to "90000",
            "local_tts_fallback" to "true"
        ).forEach { (k, v) ->
            db.insert("settings", null, ContentValues().apply {
                put("k", k)
                put("v", v)
            })
        }

        // Initial unified server bearer token
        val rawToken = TokenHasher.generateUnifiedToken()
        db.insert("server_tokens", null, ContentValues().apply {
            put("label", "Default Local Key")
            put("token_hash", TokenHasher.sha256Hex(rawToken))
            put("token_prefix", "freellmapi-••••${TokenHasher.maskHint(rawToken)}")
            put("encrypted_token", cipher.encrypt(rawToken))
            put("created_at", now)
        })
    }

    private fun insertProfileItem(db: SQLiteDatabase, profile: String, modelId: String, priority: Int) {
        db.insert("profile_items", null, ContentValues().apply {
            put("profile_name", profile)
            put("model_id", modelId)
            put("priority", priority)
        })
    }

    companion object {
        const val DATABASE_VERSION = 1

        fun insertModel(db: SQLiteDatabase, m: CatalogModel) {
            db.insertWithOnConflict("models", null, ContentValues().apply {
                put("id", m.id)
                put("platform", m.platform.id)
                put("upstream_model_id", m.upstreamModelId)
                put("display_name", m.displayName)
                put("unified_group", m.unifiedGroup)
                put("modality", m.modality.id)
                put("embedding_family", m.embeddingFamily)
                if (m.embeddingDimensions != null) put("embedding_dimensions", m.embeddingDimensions) else putNull("embedding_dimensions")
                put("context_length", m.contextLength)
                put("supports_vision", if (m.supportsVision) 1 else 0)
                put("supports_tools", if (m.supportsTools) 1 else 0)
                put("supports_reasoning", if (m.supportsReasoning) 1 else 0)
                put("intelligence_tier", m.intelligenceTier)
                if (m.rpmLimit != null) put("rpm_limit", m.rpmLimit) else putNull("rpm_limit")
                if (m.rpdLimit != null) put("rpd_limit", m.rpdLimit) else putNull("rpd_limit")
                if (m.tpmLimit != null) put("tpm_limit", m.tpmLimit) else putNull("tpm_limit")
                if (m.tpdLimit != null) put("tpd_limit", m.tpdLimit) else putNull("tpd_limit")
                put("enabled", if (m.enabled) 1 else 0)
                put("is_keyless", if (m.isKeyless) 1 else 0)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }
}
