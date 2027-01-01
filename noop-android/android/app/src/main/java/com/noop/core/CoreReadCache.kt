package com.noop.core

import com.noop.domain.GooseSessionClocks
import java.util.LinkedHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred

/**
 * W6.2 Tier 1 revision-keyed bounded LRU & single-flight read coalescing cache for hot
 * core read seams (`CoreRead`, `CoreDailyRows`, `CoreChargeProvenance`).
 *
 * Keying contract (P08/P09):
 *  - Every entry is keyed by `(storeScope, revision, zoneId, dayKey, kind, argsKey)`.
 *  - Invalidation is exact: any store write bumps `CoreRuntime.dataRevision`, timezone changes
 *    change `zoneId` (and bump revision), day rollovers change `dayKey`, and store-path /
 *    source-set switches change `storeScope` or `argsKey`.
 *  - Unavailable/error `null` results are NEVER cached (preserves retry contract); valid empty
 *    lists/answers are cached inside [Box].
 *  - Bounded by both [maxEntries] and [maxApproxBytes] via strict LRU eviction.
 *  - Concurrent identical misses coalesce onto one in-flight execution (single-flight).
 */
class CoreReadCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxApproxBytes: Long = DEFAULT_MAX_BYTES,
) {
    data class Key(
        val storeScope: String,
        val revision: Long,
        val zoneId: String,
        val dayBoundary: String,
        val kind: String,
        val args: String,
    )

    private data class Entry(
        val value: Any,
        val approxBytes: Long,
        val expiresAtMs: Long? = null,
    )

    data class Stats(
        val hits: Long,
        val misses: Long,
        val coalesced: Long,
        val evictions: Long,
        val entries: Int,
        val approxBytes: Long,
    )

    private val lock = Any()
    private val lru = LinkedHashMap<Key, Entry>(64, 0.75f, true)
    private var currentBytes: Long = 0L

    private val inFlight = ConcurrentHashMap<Key, CompletableFuture<Any?>>()
    private val suspendInFlight = ConcurrentHashMap<Key, CompletableDeferred<Any?>>()
    private val hits = AtomicLong(0L)
    private val misses = AtomicLong(0L)
    private val coalesced = AtomicLong(0L)
    private val evictions = AtomicLong(0L)

    /** Injectable deterministic barrier hook between initial LRU miss and flight registration (P2 #7 test seam). */
    @Volatile internal var onBeforeFlightRegister: (() -> Unit)? = null

    private fun lookupLocked(key: Key, nowMs: Long): Entry? {
        val entry = lru[key] ?: return null
        val exp = entry.expiresAtMs
        if (exp != null && nowMs >= exp) {
            lru.remove(key)
            currentBytes -= entry.approxBytes
            return null
        }
        return entry
    }

    /**
     * Returns a cached non-null value for [key], or coalesces concurrent misses so [loader]
     * runs once. If [loader] returns `null` or throws, nothing is cached so retries stay live.
     *
     * Performs a double-checked LRU lookup AFTER winning single-flight ownership so a caller
     * that missed the initial lookup right before a previous leader populated the cache never
     * invokes [loader] a second time (P2 #7).
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrCompute(
        key: Key,
        estimateBytes: (T) -> Long = { DEFAULT_ENTRY_BYTES },
        ttlMs: (T) -> Long? = { null },
        loader: () -> T?,
    ): T? {
        val now0 = clockMillisProvider()
        synchronized(lock) {
            lookupLocked(key, now0)?.let {
                hits.incrementAndGet()
                return it.value as T
            }
        }

        onBeforeFlightRegister?.invoke()

        val mine = CompletableFuture<Any?>()
        val existing = inFlight.putIfAbsent(key, mine)
        if (existing != null) {
            coalesced.incrementAndGet()
            return runCatching { existing.get() as T? }.getOrNull()
        }

        return try {
            val now1 = clockMillisProvider()
            synchronized(lock) {
                lookupLocked(key, now1)?.let { cached ->
                    hits.incrementAndGet()
                    mine.complete(cached.value)
                    return cached.value as T
                }
            }
            misses.incrementAndGet()
            val loaded = loader()
            if (loaded != null) {
                put(key, loaded, estimateBytes(loaded).coerceAtLeast(64L), ttlMs(loaded))
            }
            mine.complete(loaded)
            loaded
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, mine)
        }
    }

    /** Suspending twin of [getOrCompute] with coroutine-safe single-flight coalescing & double-checked LRU. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> getOrComputeSuspend(
        key: Key,
        estimateBytes: (T) -> Long = { DEFAULT_ENTRY_BYTES },
        ttlMs: (T) -> Long? = { null },
        loader: suspend () -> T?,
    ): T? {
        val now0 = clockMillisProvider()
        synchronized(lock) {
            lookupLocked(key, now0)?.let {
                hits.incrementAndGet()
                return it.value as T
            }
        }

        onBeforeFlightRegister?.invoke()

        val mine = CompletableDeferred<Any?>()
        val existing = suspendInFlight.putIfAbsent(key, mine)
        if (existing != null) {
            coalesced.incrementAndGet()
            return runCatchingCancellable { existing.await() as T? }.getOrNull()
        }

        return try {
            val now1 = clockMillisProvider()
            synchronized(lock) {
                lookupLocked(key, now1)?.let { cached ->
                    hits.incrementAndGet()
                    mine.complete(cached.value)
                    return cached.value as T
                }
            }
            misses.incrementAndGet()
            val loaded = loader()
            if (loaded != null) {
                put(key, loaded, estimateBytes(loaded).coerceAtLeast(64L), ttlMs(loaded))
            }
            mine.complete(loaded)
            loaded
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            suspendInFlight.remove(key, mine)
        }
    }

    private fun put(key: Key, value: Any, approxBytes: Long, ttlMs: Long?) {
        if (approxBytes > maxApproxBytes) return
        val expiresAt = ttlMs?.let { ttl ->
            if (ttl <= 0L) return
            clockMillisProvider() + ttl
        }
        synchronized(lock) {
            lru.remove(key)?.let { currentBytes -= it.approxBytes }
            lru[key] = Entry(value, approxBytes, expiresAt)
            currentBytes += approxBytes
            val iter = lru.entries.iterator()
            while ((lru.size > maxEntries || currentBytes > maxApproxBytes) && iter.hasNext()) {
                val eldest = iter.next()
                currentBytes -= eldest.value.approxBytes
                iter.remove()
                evictions.incrementAndGet()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            lru.clear()
            currentBytes = 0L
        }
        inFlight.clear()
        suspendInFlight.clear()
    }

    fun resetStats() {
        hits.set(0L)
        misses.set(0L)
        coalesced.set(0L)
        evictions.set(0L)
    }

    fun stats(): Stats = synchronized(lock) {
        Stats(
            hits = hits.get(),
            misses = misses.get(),
            coalesced = coalesced.get(),
            evictions = evictions.get(),
            entries = lru.size,
            approxBytes = currentBytes,
        )
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
        const val DEFAULT_MAX_BYTES = 8L * 1024L * 1024L // 8 MiB
        private const val DEFAULT_ENTRY_BYTES = 512L

        /** Process-wide shared cache for CoreRead / CoreDailyRows / CoreChargeProvenance. */
        val shared = CoreReadCache()

        private fun defaultLogicalDay(zoneId: String): String {
            val zone = runCatching { java.time.ZoneId.of(zoneId) }
                .getOrDefault(GooseSessionClocks.current().zone)
            return com.noop.domain.LogicalDay.of(
                java.time.Instant.ofEpochMilli(clockMillisProvider()),
                zone,
            ).toString()
        }

        private val sessionDay = { defaultLogicalDay(zoneProvider()) }

        /** Injectable test hooks for deterministic zone/day/revision/clock testing without Android mocks. */
        @Volatile internal var revisionProvider: () -> Long = { CoreRuntime.dataRevision.value }
        @Volatile internal var zoneProvider: () -> String = { GooseSessionClocks.current().zone.id }
        @Volatile internal var clockMillisProvider: () -> Long = { GooseSessionClocks.current().nowMs() }
        @Volatile internal var dayBoundaryProvider: () -> String = sessionDay
        @Volatile internal var storeScopeProvider: () -> String = { CoreRuntime.readerScopeToken() }

        internal fun resetProvidersForTest() {
            revisionProvider = { CoreRuntime.dataRevision.value }
            zoneProvider = { GooseSessionClocks.current().zone.id }
            clockMillisProvider = { GooseSessionClocks.current().nowMs() }
            dayBoundaryProvider = sessionDay
            storeScopeProvider = { CoreRuntime.readerScopeToken() }
        }

        internal fun key(kind: String, args: String): Key {
            val zone = zoneProvider()
            val boundary = dayBoundaryProvider
            return Key(
                storeScope = storeScopeProvider(),
                revision = revisionProvider(),
                zoneId = zone,
                dayBoundary = if (boundary === sessionDay) defaultLogicalDay(zone) else boundary(),
                kind = kind,
                args = args,
            )
        }
    }
}
