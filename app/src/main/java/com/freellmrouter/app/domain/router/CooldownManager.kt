package com.freellmrouter.app.domain.router

import com.freellmrouter.app.data.db.CooldownRecord
import com.freellmrouter.app.data.db.RouterRepository

interface CooldownStore {
    fun loadAll(): List<CooldownRecord>
    fun upsert(record: CooldownRecord)
}

class InMemoryCooldownStore : CooldownStore {
    private val map = mutableMapOf<String, CooldownRecord>()
    override fun loadAll(): List<CooldownRecord> = map.values.toList()
    override fun upsert(record: CooldownRecord) {
        map["${record.keyId}|${record.modelId}"] = record
    }
}

class RepositoryCooldownStore(private val repo: RouterRepository) : CooldownStore {
    override fun loadAll(): List<CooldownRecord> = repo.loadCooldowns()
    override fun upsert(record: CooldownRecord) = repo.upsertCooldown(record)
}

class CooldownManager(
    private val clock: () -> Long = System::currentTimeMillis,
    private val store: CooldownStore = InMemoryCooldownStore()
) {
    private val lock = Any()
    private val records = mutableMapOf<String, CooldownRecord>()

    init {
        store.loadAll().forEach { rec ->
            records["${rec.keyId}|${rec.modelId}"] = rec
        }
    }

    private fun key(keyId: Long, modelId: String) = "$keyId|$modelId"

    fun isCoolingDown(keyId: Long, modelId: String): Boolean = synchronized(lock) {
        val rec = records[key(keyId, modelId)] ?: return false
        rec.expiresAt > clock()
    }

    fun isKeyCoolingDown(keyId: Long): Boolean = isCoolingDown(keyId, KEY_WIDE_MODEL)

    fun keyCooldownRemainingMs(keyId: Long, nowMs: Long = clock()): Long =
        remainingMs(keyId, KEY_WIDE_MODEL, nowMs)

    fun remainingMs(keyId: Long, modelId: String, nowMs: Long = clock()): Long = synchronized(lock) {
        val rec = records[key(keyId, modelId)] ?: return 0L
        (rec.expiresAt - nowMs).coerceAtLeast(0L)
    }

    fun statsFor(keyId: Long, modelId: String): CooldownRecord? = synchronized(lock) {
        records[key(keyId, modelId)]
    }

    fun recordFailure(
        keyId: Long,
        modelId: String,
        httpStatus: Int,
        retryAfterSec: Long? = null,
        dailyExhausted: Boolean = false
    ) = synchronized(lock) {
        val now = clock()
        val k = key(keyId, modelId)
        val cur = records[k]
        val failures = (cur?.consecutiveFailures ?: 0) + 1
        val baseMs = when {
            dailyExhausted || httpStatus == 402 -> 6 * 60 * 60_000L
            httpStatus == 401 || httpStatus == 403 -> 15 * 60_000L
            httpStatus == 429 -> 15_000L * (1L shl (failures - 1).coerceAtMost(5))
            else -> 10_000L * (1L shl (failures - 1).coerceAtMost(4))
        }
        val retryMs = (retryAfterSec ?: 0L).coerceAtLeast(0L) * 1000L
        val cooldownMs = maxOf(baseMs, retryMs).coerceAtMost(24 * 60 * 60_000L)
        upsertFailureRecordLocked(keyId, modelId, cooldownMs, failures, now)
        if (httpStatus == 402 || httpStatus == 401 || httpStatus == 403) {
            upsertFailureRecordLocked(keyId, KEY_WIDE_MODEL, cooldownMs, failures, now)
        }
    }

    private fun upsertFailureRecordLocked(
        keyId: Long,
        targetModelId: String,
        cooldownMs: Long,
        failures: Int,
        now: Long
    ) {
        val k = key(keyId, targetModelId)
        val cur = records[k]
        val updated = CooldownRecord(
            keyId = keyId,
            modelId = targetModelId,
            expiresAt = now + cooldownMs,
            consecutiveFailures = failures,
            ewmaTtftMs = cur?.ewmaTtftMs ?: 800.0,
            ewmaTotalMs = cur?.ewmaTotalMs ?: 1500.0,
            successCount = cur?.successCount ?: 0,
            failureCount = (cur?.failureCount ?: 0) + 1
        )
        records[k] = updated
        store.upsert(updated)
    }

    fun recordSuccess(keyId: Long, modelId: String, ttftMs: Long, totalMs: Long) = synchronized(lock) {
        val k = key(keyId, modelId)
        val cur = records[k]
        val alpha = 0.25
        val newTtft = if (cur == null) ttftMs.toDouble().coerceAtLeast(1.0)
        else (1 - alpha) * cur.ewmaTtftMs + alpha * ttftMs.toDouble().coerceAtLeast(1.0)
        val newTotal = if (cur == null) totalMs.toDouble().coerceAtLeast(1.0)
        else (1 - alpha) * cur.ewmaTotalMs + alpha * totalMs.toDouble().coerceAtLeast(1.0)
        val updated = CooldownRecord(
            keyId = keyId,
            modelId = modelId,
            expiresAt = 0L,
            consecutiveFailures = 0,
            ewmaTtftMs = newTtft,
            ewmaTotalMs = newTotal,
            successCount = (cur?.successCount ?: 0) + 1,
            failureCount = cur?.failureCount ?: 0
        )
        records[k] = updated
        store.upsert(updated)
        records[key(keyId, KEY_WIDE_MODEL)]?.let { keyRec ->
            if (keyRec.expiresAt > 0L) {
                val cleared = keyRec.copy(expiresAt = 0L, consecutiveFailures = 0)
                records[key(keyId, KEY_WIDE_MODEL)] = cleared
                store.upsert(cleared)
            }
        }
    }

    companion object {
        const val KEY_WIDE_MODEL = "__key__"
    }
}
