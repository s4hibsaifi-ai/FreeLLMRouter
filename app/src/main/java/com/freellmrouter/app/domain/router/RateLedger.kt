package com.freellmrouter.app.domain.router

import com.freellmrouter.app.data.db.LedgerEntry
import com.freellmrouter.app.data.db.RouterRepository
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.Platform
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

interface LedgerStore {
    fun loadAll(): List<LedgerEntry>
    fun upsert(entry: LedgerEntry)
}

class InMemoryLedgerStore : LedgerStore {
    private val map = mutableMapOf<String, LedgerEntry>()
    override fun loadAll(): List<LedgerEntry> = map.values.toList()
    override fun upsert(entry: LedgerEntry) {
        map["${entry.keyId}|${entry.modelId}|${entry.windowType}|${entry.windowKey}"] = entry
    }
}

class RepositoryLedgerStore(private val repo: RouterRepository) : LedgerStore {
    override fun loadAll(): List<LedgerEntry> = repo.loadLedger()
    override fun upsert(entry: LedgerEntry) = repo.upsertLedger(entry)
}

class RateLedger(
    private val clock: () -> Long = System::currentTimeMillis,
    private val store: LedgerStore
) {
    private val lock = Any()
    private val entries = mutableMapOf<String, LedgerEntry>()

    init {
        store.loadAll().forEach { e ->
            entries[cacheKey(e.keyId, e.modelId, e.windowType, e.windowKey)] = e
        }
    }

    private fun cacheKey(keyId: Long, modelId: String, windowType: String, windowKey: String): String =
        "$keyId|$modelId|$windowType|$windowKey"

    fun minuteBucketKey(nowMs: Long = clock()): String = (nowMs / 60_000L).toString()

    fun utcDayKey(nowMs: Long = clock()): String =
        LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC).toString()

    fun pacificDayKey(nowMs: Long = clock()): String =
        LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), PACIFIC_ZONE).toString()

    private fun hourBucket(nowMs: Long): Long = nowMs / 3_600_000L

    private fun dailyWindowType(platform: Platform): String =
        if (platform == Platform.GOOGLE) WIN_RPD_PACIFIC else WIN_RPD_HOUR

    private fun dailyTotals(keyId: Long, model: CatalogModel, nowMs: Long): Pair<Int, Int> {
        return if (model.platform == Platform.GOOGLE) {
            val e = entries[cacheKey(keyId, model.id, WIN_RPD_PACIFIC, pacificDayKey(nowMs))]
            (e?.requestCount ?: 0) to (e?.tokenCount ?: 0)
        } else {
            val curHour = hourBucket(nowMs)
            var reqs = 0
            var toks = 0
            for (h in (curHour - 23)..curHour) {
                entries[cacheKey(keyId, model.id, WIN_RPD_HOUR, h.toString())]?.let {
                    reqs += it.requestCount
                    toks += it.tokenCount
                }
            }
            reqs to toks
        }
    }

    fun canAccept(keyId: Long, model: CatalogModel, estimatedTokens: Int = 0): Boolean = synchronized(lock) {
        canAcceptLocked(keyId, model, estimatedTokens, clock())
    }

    /** Returns 0 if ready now, ms until next minute reset if RPM/TPM capped, or null if daily quota exhausted. */
    fun nextRecoveryMs(
        keyId: Long,
        model: CatalogModel,
        estimatedTokens: Int = 0,
        nowMs: Long = clock()
    ): Long? = synchronized(lock) {
        val (rpdUsed, tpdUsed) = dailyTotals(keyId, model, nowMs)
        if (model.rpdLimit != null && rpdUsed >= model.rpdLimit) return@synchronized null
        if (model.tpdLimit != null && tpdUsed + estimatedTokens > model.tpdLimit) return@synchronized null

        val minEntry = entries[cacheKey(keyId, model.id, WIN_RPM, minuteBucketKey(nowMs))]
        val rpmUsed = minEntry?.requestCount ?: 0
        val tpmUsed = minEntry?.tokenCount ?: 0
        val minExhausted = (model.rpmLimit != null && rpmUsed >= model.rpmLimit) ||
            (model.tpmLimit != null && tpmUsed + estimatedTokens > model.tpmLimit)
        if (!minExhausted) 0L else ((60_000L - (nowMs % 60_000L)) + 250L)
    }

    /** Fraction of quota remaining (0.0..1.0) across configured rate/token caps for routing headroom bias. */
    fun headroomRatio(keyId: Long, model: CatalogModel, nowMs: Long = clock()): Double = synchronized(lock) {
        val minEntry = entries[cacheKey(keyId, model.id, WIN_RPM, minuteBucketKey(nowMs))]
        val rpmUsed = minEntry?.requestCount ?: 0
        val tpmUsed = minEntry?.tokenCount ?: 0
        val (rpdUsed, tpdUsed) = dailyTotals(keyId, model, nowMs)
        val ratios = mutableListOf<Double>()
        model.rpmLimit?.takeIf { it > 0 }?.let { ratios += (1.0 - rpmUsed.toDouble() / it).coerceIn(0.0, 1.0) }
        model.rpdLimit?.takeIf { it > 0 }?.let { ratios += (1.0 - rpdUsed.toDouble() / it).coerceIn(0.0, 1.0) }
        model.tpmLimit?.takeIf { it > 0 }?.let { ratios += (1.0 - tpmUsed.toDouble() / it).coerceIn(0.0, 1.0) }
        model.tpdLimit?.takeIf { it > 0 }?.let { ratios += (1.0 - tpdUsed.toDouble() / it).coerceIn(0.0, 1.0) }
        ratios.minOrNull() ?: 0.85
    }

    private fun canAcceptLocked(keyId: Long, model: CatalogModel, estimatedTokens: Int, nowMs: Long): Boolean {
        val minEntry = entries[cacheKey(keyId, model.id, WIN_RPM, minuteBucketKey(nowMs))]
        val rpmUsed = minEntry?.requestCount ?: 0
        val tpmUsed = minEntry?.tokenCount ?: 0
        if (model.rpmLimit != null && rpmUsed >= model.rpmLimit) return false
        if (model.tpmLimit != null && tpmUsed + estimatedTokens > model.tpmLimit) return false

        val (rpdUsed, tpdUsed) = dailyTotals(keyId, model, nowMs)
        if (model.rpdLimit != null && rpdUsed >= model.rpdLimit) return false
        if (model.tpdLimit != null && tpdUsed + estimatedTokens > model.tpdLimit) return false

        return true
    }

    data class KeyModelUsage(
        val rpmUsed: Int = 0,
        val tpmUsed: Int = 0,
        val rpdUsed: Int = 0,
        val tpdUsed: Int = 0
    )

    fun usageFor(keyId: Long, model: CatalogModel): KeyModelUsage = synchronized(lock) {
        val nowMs = clock()
        val minEntry = entries[cacheKey(keyId, model.id, WIN_RPM, minuteBucketKey(nowMs))]
        val (rpdUsed, tpdUsed) = dailyTotals(keyId, model, nowMs)
        KeyModelUsage(
            rpmUsed = minEntry?.requestCount ?: 0,
            tpmUsed = minEntry?.tokenCount ?: 0,
            rpdUsed = rpdUsed,
            tpdUsed = tpdUsed
        )
    }

    fun reserveAndRecord(
        keyId: Long,
        model: CatalogModel,
        promptTokens: Int = 0,
        completionTokens: Int = 0
    ): Boolean = synchronized(lock) {
        val nowMs = clock()
        val totalTokens = (promptTokens + completionTokens).coerceAtLeast(0)
        if (!canAcceptLocked(keyId, model, totalTokens, nowMs)) return false

        incrementLocked(keyId, model.id, WIN_RPM, minuteBucketKey(nowMs), 1, totalTokens)
        if (model.platform == Platform.GOOGLE) {
            incrementLocked(keyId, model.id, WIN_RPD_PACIFIC, pacificDayKey(nowMs), 1, totalTokens)
        } else {
            incrementLocked(keyId, model.id, WIN_RPD_HOUR, hourBucket(nowMs).toString(), 1, totalTokens)
        }
        incrementLocked(keyId, "_provider_${model.platform.id}", WIN_PROVIDER_UTC, utcDayKey(nowMs), 1, totalTokens)
        true
    }

    fun recordTokensOnly(keyId: Long, model: CatalogModel, promptTokens: Int, completionTokens: Int) = synchronized(lock) {
        val nowMs = clock()
        val totalTokens = (promptTokens + completionTokens).coerceAtLeast(0)
        if (totalTokens == 0) return@synchronized
        incrementLocked(keyId, model.id, WIN_RPM, minuteBucketKey(nowMs), 0, totalTokens)
        if (model.platform == Platform.GOOGLE) {
            incrementLocked(keyId, model.id, WIN_RPD_PACIFIC, pacificDayKey(nowMs), 0, totalTokens)
        } else {
            incrementLocked(keyId, model.id, WIN_RPD_HOUR, hourBucket(nowMs).toString(), 0, totalTokens)
        }
        incrementLocked(keyId, "_provider_${model.platform.id}", WIN_PROVIDER_UTC, utcDayKey(nowMs), 0, totalTokens)
    }

    fun syncFromHeaders(keyId: Long, model: CatalogModel, headers: Map<String, String>) = synchronized(lock) {
        val nowMs = clock()
        val lower = headers.entries.associate { (k, v) -> k.lowercase() to v.trim() }
        val remReq = lower["x-ratelimit-remaining-requests"]?.toIntOrNull()
        val remTok = lower["x-ratelimit-remaining-tokens"]?.toIntOrNull()
        if (remReq != null && remReq <= 0 && model.rpmLimit != null) {
            val mk = minuteBucketKey(nowMs)
            val ck = cacheKey(keyId, model.id, WIN_RPM, mk)
            val cur = entries[ck]
            val clamped = LedgerEntry(
                keyId = keyId,
                modelId = model.id,
                windowType = WIN_RPM,
                windowKey = mk,
                requestCount = maxOf(cur?.requestCount ?: 0, model.rpmLimit),
                tokenCount = cur?.tokenCount ?: 0
            )
            entries[ck] = clamped
            store.upsert(clamped)
        }
        if (remTok != null && remTok <= 0 && model.tpmLimit != null) {
            val mk = minuteBucketKey(nowMs)
            val ck = cacheKey(keyId, model.id, WIN_RPM, mk)
            val cur = entries[ck]
            val clamped = LedgerEntry(
                keyId = keyId,
                modelId = model.id,
                windowType = WIN_RPM,
                windowKey = mk,
                requestCount = cur?.requestCount ?: 0,
                tokenCount = maxOf(cur?.tokenCount ?: 0, model.tpmLimit)
            )
            entries[ck] = clamped
            store.upsert(clamped)
        }
    }

    private fun incrementLocked(
        keyId: Long,
        modelId: String,
        windowType: String,
        windowKey: String,
        reqDelta: Int,
        tokenDelta: Int
    ) {
        val ck = cacheKey(keyId, modelId, windowType, windowKey)
        val cur = entries[ck]
        val updated = LedgerEntry(
            keyId = keyId,
            modelId = modelId,
            windowType = windowType,
            windowKey = windowKey,
            requestCount = (cur?.requestCount ?: 0) + reqDelta,
            tokenCount = (cur?.tokenCount ?: 0) + tokenDelta
        )
        entries[ck] = updated
        store.upsert(updated)
    }

    companion object {
        private val PACIFIC_ZONE = ZoneId.of("America/Los_Angeles")
        private const val WIN_RPM = "rpm"
        private const val WIN_RPD_PACIFIC = "rpd_la"
        private const val WIN_RPD_HOUR = "rpd_hr"
        private const val WIN_PROVIDER_UTC = "prov_utc"
    }
}
