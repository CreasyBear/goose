package com.noop.perf

import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreDailyRows
import com.noop.core.CoreRead
import com.noop.core.CoreReadCache
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.data.DailyMetric
import com.noop.data.SleepSession
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * W6.2 P09 — Warm re-entry (100x replay), invalidation matrix, authoritative CoreShadow scope
 * switches (P1 #1), double-checked single-flight LRU (P2 #7), temporal settledness & local-day
 * cutoff expiry (P2 #5), bounded LRU/byte eviction, habitual midsleep caching (F06), and
 * provenance chunking (F11).
 */
class WarmReplayAndInvalidationCacheTest {

    @After
    fun tearDown() {
        CoreReadCache.resetProvidersForTest()
        CoreReadCache.shared.clear()
        CoreReadCache.shared.onBeforeFlightRegister = null
        CoreRuntime.resetScopeForTest()
    }

    @Test
    fun warmReplay100xAndInvalidationMatrixAndNullRetryContract() {
        val cache = CoreReadCache(maxEntries = 16, maxApproxBytes = 64 * 1024L)
        var rev = 10L
        var zone = "UTC"
        var dayBoundary = "2026-01-15"
        var storeScope = "store-a"
        val loads = AtomicInteger(0)

        fun readKey(kind: String, args: String) =
            CoreReadCache.Key(storeScope, rev, zone, dayBoundary, kind, args)

        // 100x replay of 30d trend + selected-day + 3-day nights + naps at unchanged revision -> 4 total loads
        repeat(100) {
            cache.getOrCompute(readKey("read.series", "charge:30d")) { loads.incrementAndGet(); "series-v$rev" }
            cache.getOrCompute(readKey("read.day", "2026-01-15")) { loads.incrementAndGet(); "day-v$rev" }
            cache.getOrCompute(readKey("read.nights", "3d")) { loads.incrementAndGet(); "nights-v$rev" }
            cache.getOrCompute(readKey("read.naps", "3d")) { loads.incrementAndGet(); emptyList<String>() }
        }
        assertEquals("100x warm replay must perform exactly 1 load per unique key", 4, loads.get())
        assertEquals(396L, cache.stats().hits)

        // Invalidate via revision bump (e.g., night edit / metric backfill) -> refreshes exactly once
        rev = 11L
        val afterEdit = cache.getOrCompute(readKey("read.day", "2026-01-15")) { loads.incrementAndGet(); "day-v11" }
        assertEquals("day-v11", afterEdit)
        assertEquals(5, loads.get())

        // Invalidate via timezone switch (UTC -> America/New_York -> Australia/Perth) -> refreshes once each
        zone = "America/New_York"
        assertEquals("day-ny", cache.getOrCompute(readKey("read.day", "2026-01-15")) { loads.incrementAndGet(); "day-ny" })
        zone = "Australia/Perth"
        assertEquals("day-perth", cache.getOrCompute(readKey("read.day", "2026-01-15")) { loads.incrementAndGet(); "day-perth" })
        assertEquals(7, loads.get())

        // Invalidate via synthetic day-boundary rollover
        dayBoundary = "2026-01-16"
        assertEquals("day-next", cache.getOrCompute(readKey("read.day", "2026-01-15")) { loads.incrementAndGet(); "day-next" })
        assertEquals(8, loads.get())

        // Store-scope isolation prevents cross-store cache collisions
        storeScope = "store-b"
        assertEquals("day-b", cache.getOrCompute(readKey("read.day", "2026-01-15")) { loads.incrementAndGet(); "day-b" })
        assertEquals(9, loads.get())

        // Null (error/unavailable) is NEVER cached; valid empty list IS cached
        val nullLoads = AtomicInteger(0)
        assertNull(cache.getOrCompute(readKey("read.day", "missing")) { nullLoads.incrementAndGet(); null })
        assertNull(cache.getOrCompute(readKey("read.day", "missing")) { nullLoads.incrementAndGet(); null })
        assertEquals("Null failures must not be cached", 2, nullLoads.get())

        val emptyLoads = AtomicInteger(0)
        assertEquals(emptyList<String>(), cache.getOrCompute(readKey("read.naps", "empty")) { emptyLoads.incrementAndGet(); emptyList<String>() })
        assertEquals(emptyList<String>(), cache.getOrCompute(readKey("read.naps", "empty")) { emptyLoads.incrementAndGet(); emptyList<String>() })
        assertEquals("Valid empty results must be cached", 1, emptyLoads.get())
    }

    @Test
    fun singleFlightCoalescingAndBoundedLruEviction() {
        val cache = CoreReadCache(maxEntries = 4, maxApproxBytes = 2048L)
        val key = CoreReadCache.Key("s", 1L, "UTC", "2026-01-15", "read.dailyRows", "3650d")
        val loaderCalls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map {
                pool.submit<String?> {
                    cache.getOrCompute(key, estimateBytes = { 256L }) {
                        loaderCalls.incrementAndGet()
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        "coalesced-snapshot"
                    }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Give peer threads a moment to park on the in-flight future, then release
            release.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(List(threads) { "coalesced-snapshot" }, results)
            assertEquals("Concurrent misses must coalesce to 1 execution", 1, loaderCalls.get())
        } finally {
            pool.shutdownNow()
        }

        // Eviction bound: insert 10 entries into maxEntries=4 cache
        for (i in 0 until 10) {
            cache.getOrCompute(
                CoreReadCache.Key("s", 1L, "UTC", "2026-01-15", "k", "$i"),
                estimateBytes = { 256L },
            ) { "v$i" }
        }
        val st = cache.stats()
        assertTrue("Entries (${st.entries}) must stay <= maxEntries (4)", st.entries <= 4)
        assertTrue("Bytes (${st.approxBytes}) must stay <= maxApproxBytes (2048)", st.approxBytes <= 2048L)
        assertTrue("Evictions must be tracked", st.evictions > 0)
    }

    @Test
    fun habitualMidsleepCachesAcross100CallsAndRefreshesOnRevision() = runTest {
        val sleepQueryCalls = AtomicInteger(0)
        var rev = 1L
        val base = 1_451_606_400L
        val sessions = (0 until 30).map { d ->
            val t = base + d * 86_400L
            SleepSession("my-whoop", t - 3_600L, t + 7 * 3_600L)
        }
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "pairedDevices" -> emptyList<Any>()
                "sleepSessions" -> {
                    sleepQueryCalls.incrementAndGet()
                    val dev = args[0] as String
                    if (dev == "my-whoop") sessions else emptyList()
                }
                else -> throw UnsupportedOperationException("Unexpected DAO call: ${method.name}")
            }
        } as WhoopDao

        val repo = WhoopRepository(dao).apply {
            revisionProvider = { rev }
            clockSeconds = { base + 31 * 86_400L }
        }

        val first = repo.habitualMidsleepSec("my-whoop", days = 4000)
        val callsAfterCold = sleepQueryCalls.get()
        assertEquals("Single-device cold learner reads imported + computed once each", 2, callsAfterCold)

        repeat(99) {
            assertEquals(first, repo.habitualMidsleepSec("my-whoop", days = 4000))
        }
        assertEquals("100x warm habitualMidsleepSec must NOT re-read sleep history", callsAfterCold, sleepQueryCalls.get())

        // Revision bump refreshes exactly once
        rev = 2L
        assertEquals(first, repo.habitualMidsleepSec("my-whoop", days = 4000))
        assertEquals(callsAfterCold + 2, sleepQueryCalls.get())
    }

    @Test
    fun chargeProvenanceWideRangeUsesBounded400DayChunks() {
        // Boundary checks: 399 -> 1, 400 -> 1, 401 -> 2, 1000 -> 3, 3650 -> 10
        assertEquals(1, CoreChargeProvenance.chunkDayRange("2016-01-01", "2017-02-02").size) // 399d (2016 leap)
        assertEquals(1, CoreChargeProvenance.chunkDayRange("2016-01-01", "2017-02-03").size) // 400d
        assertEquals(2, CoreChargeProvenance.chunkDayRange("2016-01-01", "2017-02-04").size) // 401d

        val chunks1000 = CoreChargeProvenance.chunkDayRange("2016-01-01", "2018-09-26") // 1000 inclusive days
        assertEquals(3, chunks1000.size)

        val chunks3650 = CoreChargeProvenance.chunkDayRange("2016-01-01", "2025-12-28") // 3650 inclusive days
        assertEquals(10, chunks3650.size)

        // Verify forWideRange executes ceil(D/400) calls, NEVER D calls
        val invocations = AtomicInteger(0)
        val merged = CoreChargeProvenance.forWideRange("2016-01-01", "2025-12-28") { from, _ ->
            invocations.incrementAndGet()
            listOf(
                ChargeProvenance(
                    day = from,
                    state = "scored",
                    modelVersion = "v5.4",
                    modelOrdinal = 1,
                    constantsFingerprint = "fp",
                    scoreRaw = 75.0,
                    preCapRaw = 75.0,
                    displayInt = 75,
                    band = "green",
                    reason = "ok",
                    reasonCode = 0,
                    reasonDetail = null,
                    confidence = "high",
                    confidenceCode = 3,
                    lowCausesMask = 0,
                    lowCauses = emptyList(),
                    flagsMask = 0,
                    flags = emptyList(),
                    compositeZ = 0.5,
                    anchorDay = from,
                    hrvEpochDay = null,
                    recoveryEpochDay = null,
                    evidence = ChargeEvidence.EMPTY,
                    terms = emptyList(),
                    challengers = null,
                    recalSnapshot = null,
                ),
            )
        }
        assertEquals(10, invocations.get())
        assertEquals(10, merged?.size)
    }

    @Test
    fun productionKeyFactoryInvalidatesAcrossCoreShadowFollowActiveAndFollowDevicesSwitches() {
        val cache = CoreReadCache(maxEntries = 32, maxApproxBytes = 256 * 1024L)
        CoreReadCache.resetProvidersForTest()
        CoreReadCache.dayBoundaryProvider = { "2026-01-15" }
        CoreReadCache.zoneProvider = { "UTC" }

        val nativeCalls = mutableListOf<String>()
        CoreRuntime.resetScopeForTest(
            started = true,
            storeGen = 1L,
            activeId = "whoop-A",
            registered = listOf("whoop-A"),
            invoker = { args ->
                nativeCalls.add(args)
                """{"ok":true}"""
            },
        )

        // Verify production key factory embeds real CoreShadow reader scope (never hardcoded constant)
        val keyA = CoreReadCache.key("read.day", "2026-01-14")
        assertTrue(keyA.storeScope.contains("1:whoop-A:"))
        assertFalse(keyA.storeScope.contains("default-core-store"))

        val loads = AtomicInteger(0)
        fun readDayForCurrentScope(): CoreRead.Day? = CoreRead.dayCached("2026-01-14", cache) {
            loads.incrementAndGet()
            val active = CoreRuntime.readerScope.activeDeviceId
            CoreRead.Day(
                day = "2026-01-14",
                charge = if (active == "whoop-A") 55.0 else 88.0,
                effort = null, rest = null, sleepMinutes = null, deepMinutes = null, remMinutes = null,
                lightMinutes = null, efficiency = null, restingHr = null, hrv = null, respRate = null,
                spo2 = null, skinTempDev = null, steps = null,
            )
        }

        val rowsLoads = AtomicInteger(0)
        fun readDailyRows(): List<DailyMetric>? = CoreDailyRows.rowsCached("2026-01-01", "2026-01-15", "shared", cache) {
            rowsLoads.incrementAndGet()
            listOf(DailyMetric(deviceId = CoreRuntime.readerScope.activeDeviceId, day = "2026-01-14", recovery = 55.0))
        }

        // Warm cache under Device A
        assertEquals(55.0, readDayForCurrentScope()?.charge)
        assertEquals(55.0, readDayForCurrentScope()?.charge)
        assertEquals(1, loads.get())
        assertEquals("whoop-A", readDailyRows()?.single()?.deviceId)
        assertEquals(1, rowsLoads.get())

        val revBeforeSwitch = CoreRuntime.dataRevision.value
        val scopeBeforeSwitch = CoreRuntime.readerScope

        // Switch active strap to Device B via real CoreRuntime.followActive -> MUST update scope AND bump dataRevision!
        StrapNativeSession.followActive("whoop-B")
        assertEquals("whoop-B", CoreRuntime.readerScope.activeDeviceId)
        assertNotEquals(scopeBeforeSwitch, CoreRuntime.readerScope)
        assertTrue(CoreRuntime.dataRevision.value > revBeforeSwitch)
        assertEquals(88.0, readDayForCurrentScope()?.charge)
        assertEquals("Device A row MUST NOT leak after switching to Device B", 2, loads.get())
        assertEquals("whoop-B", readDailyRows()?.single()?.deviceId)
        assertEquals(2, rowsLoads.get())

        // Changing registered WHOOP source list via applyDevicesUpdate (followDevices path) MUST invalidate too!
        val revBeforeReg = CoreRuntime.dataRevision.value
        val hashBeforeReg = CoreRuntime.readerScope.registeredSourcesHash
        assertTrue(CoreRuntime.applyDevicesUpdate(activeId = null, registered = listOf("whoop-A", "whoop-B", "whoop-C")))
        assertNotEquals(hashBeforeReg, CoreRuntime.readerScope.registeredSourcesHash)
        assertTrue(CoreRuntime.dataRevision.value > revBeforeReg)
        readDayForCurrentScope()
        assertEquals("Registered source change must invalidate cached read", 3, loads.get())

        // Failed shadow.devices call must NOT advance scope or revision!
        val revBeforeFail = CoreRuntime.dataRevision.value
        val scopeBeforeFail = CoreRuntime.readerScope
        assertFalse(CoreRuntime.applyDevicesUpdate("whoop-D", listOf("whoop-D")) { null })
        assertEquals(scopeBeforeFail, CoreRuntime.readerScope)
        assertEquals(revBeforeFail, CoreRuntime.dataRevision.value)
        assertEquals(2, nativeCalls.size)
    }

    @Test
    fun concurrentFollowActiveAndFollowDevicesNeverLeaveScopeDisagreeingWithNative() {
        // W6.2 N1 deterministic barrier: Thread A enters native shadow.devices("whoop-A") while
        // holding scopeLock; Thread B calls followActive("whoop-B") and MUST block before invoking
        // native until Thread A finishes BOTH native update AND Kotlin scope/revision publication.
        val nativeLastActive = AtomicReference("whoop-init")
        val nativeLastRegistered = AtomicReference(listOf("whoop-init"))
        val nativeOrder = Collections.synchronizedList(mutableListOf<String>())
        val threadAInNative = CountDownLatch(1)
        val releaseThreadA = CountDownLatch(1)

        CoreRuntime.resetScopeForTest(
            started = true,
            storeGen = 1L,
            activeId = "whoop-init",
            registered = listOf("whoop-init"),
            invoker = { args ->
                val json = org.json.JSONObject(args)
                val active = json.optString("active", "")
                if (active.isNotEmpty()) nativeLastActive.set(active)
                val regArr = json.optJSONArray("registered")
                if (regArr != null) {
                    nativeLastRegistered.set((0 until regArr.length()).map { regArr.getString(it) })
                }
                nativeOrder.add(active)
                if (active == "whoop-A") {
                    threadAInNative.countDown()
                    assertTrue(releaseThreadA.await(5, TimeUnit.SECONDS))
                }
                """{"ok":true}"""
            },
        )

        val threadA = Thread({
            assertTrue(CoreRuntime.applyDevicesUpdate("whoop-A", listOf("whoop-A")))
        }, "w62-n1-thread-a")
        val threadB = Thread({
            StrapNativeSession.followActive("whoop-B")
        }, "w62-n1-thread-b")

        threadA.start()
        assertTrue(threadAInNative.await(5, TimeUnit.SECONDS))

        threadB.start()
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (threadB.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs) {
            Thread.sleep(2)
        }
        assertEquals(
            "Thread B must block on scopeLock instead of overtaking Thread A in native shadow.devices",
            Thread.State.BLOCKED,
            threadB.state,
        )
        assertEquals("whoop-A", nativeLastActive.get())
        assertEquals(listOf("whoop-A"), nativeOrder.toList())

        releaseThreadA.countDown()
        threadA.join(5_000)
        threadB.join(5_000)
        assertFalse(threadA.isAlive)
        assertFalse(threadB.isAlive)

        assertEquals(listOf("whoop-A", "whoop-B"), nativeOrder.toList())
        assertEquals("whoop-B", nativeLastActive.get())
        assertEquals(nativeLastActive.get(), CoreRuntime.readerScope.activeDeviceId)
        assertEquals(
            CoreRuntime.hashRegisteredSources(nativeLastRegistered.get()),
            CoreRuntime.readerScope.registeredSourcesHash,
        )

        // Concurrent wave stress: racing followActive + applyDevicesUpdate across 4 threads must
        // NEVER leave CoreRuntime.readerScope disagreeing with the last-applied native state.
        CoreRuntime.resetScopeForTest(
            started = true,
            storeGen = 2L,
            activeId = "whoop-0",
            registered = listOf("whoop-0"),
            invoker = { args ->
                val json = org.json.JSONObject(args)
                val active = json.optString("active", "")
                if (active.isNotEmpty()) nativeLastActive.set(active)
                val regArr = json.optJSONArray("registered")
                if (regArr != null) {
                    nativeLastRegistered.set((0 until regArr.length()).map { regArr.getString(it) })
                }
                Thread.yield()
                """{"ok":true}"""
            },
        )
        nativeLastActive.set("whoop-0")
        nativeLastRegistered.set(listOf("whoop-0"))

        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(60) { wave ->
                val startGate = CountDownLatch(1)
                val futs = listOf(
                    pool.submit {
                        startGate.await(5, TimeUnit.SECONDS)
                        StrapNativeSession.followActive("whoop-a-$wave")
                    },
                    pool.submit {
                        startGate.await(5, TimeUnit.SECONDS)
                        CoreRuntime.applyDevicesUpdate("whoop-b-$wave", listOf("whoop-0", "whoop-b-$wave"))
                    },
                    pool.submit {
                        startGate.await(5, TimeUnit.SECONDS)
                        StrapNativeSession.followActive("whoop-c-$wave")
                    },
                    pool.submit {
                        startGate.await(5, TimeUnit.SECONDS)
                        CoreRuntime.applyDevicesUpdate(null, listOf("whoop-0", "whoop-a-$wave", "whoop-c-$wave"))
                    },
                )
                startGate.countDown()
                futs.forEach { it.get(5, TimeUnit.SECONDS) }

                assertEquals(
                    "Wave $wave: Kotlin activeDeviceId must match last-applied native activeDeviceId",
                    nativeLastActive.get(),
                    CoreRuntime.readerScope.activeDeviceId,
                )
                assertEquals(
                    "Wave $wave: Kotlin registeredSourcesHash must match last-applied native registered list",
                    CoreRuntime.hashRegisteredSources(nativeLastRegistered.get()),
                    CoreRuntime.readerScope.registeredSourcesHash,
                )
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun doubleCheckedLruInsideSingleFlightWinnerPreventsDuplicateLoaderExecution() {
        val cache = CoreReadCache(maxEntries = 16, maxApproxBytes = 64 * 1024L)
        val key = CoreReadCache.Key("scope", 1L, "UTC", "2026-01-15", "read.day", "2026-01-15")
        val loaderCalls = AtomicInteger(0)

        val threadBMissedInitialLru = CountDownLatch(1)
        val threadAFinishedPopulate = CountDownLatch(1)
        val hookHits = AtomicInteger(0)

        // Deterministically force BOTH Thread A and Thread B to miss initial LRU, pause Thread B
        // right before putIfAbsent until Thread A has populated LRU and removed its flight, then
        // let Thread B win putIfAbsent and verify double-checked LRU serves cached value without calling loader!
        cache.onBeforeFlightRegister = {
            if (hookHits.incrementAndGet() == 2) {
                threadBMissedInitialLru.countDown()
                assertTrue(threadAFinishedPopulate.await(5, TimeUnit.SECONDS))
            }
        }

        val pool = Executors.newFixedThreadPool(2)
        try {
            // Start Thread B first? Wait: we want hookHit #1 = Thread A (does not block), hookHit #2 = Thread B (pauses).
            // Use an explicit barrier so Thread A waits until Thread B has ALSO missed initial LRU!
            val threadAInLoader = CountDownLatch(1)
            val letThreadAFinish = CountDownLatch(1)

            val futA = pool.submit<String?> {
                cache.getOrCompute(key) {
                    loaderCalls.incrementAndGet()
                    threadAInLoader.countDown()
                    assertTrue(letThreadAFinish.await(5, TimeUnit.SECONDS))
                    "authoritative-value"
                }
            }
            assertTrue(threadAInLoader.await(5, TimeUnit.SECONDS))

            // Now Thread B misses initial LRU (still empty!), hits hook #2, and parks BEFORE putIfAbsent
            val futB = pool.submit<String?> {
                cache.getOrCompute(key) {
                    loaderCalls.incrementAndGet()
                    "duplicate-should-never-run"
                }
            }
            assertTrue(threadBMissedInitialLru.await(5, TimeUnit.SECONDS))

            // Let Thread A finish, populate LRU, and remove its in-flight entry
            letThreadAFinish.countDown()
            assertEquals("authoritative-value", futA.get(5, TimeUnit.SECONDS))

            // Now wake Thread B: inFlight is empty, so Thread B WINS putIfAbsent, but double-checked LRU MUST catch it!
            threadAFinishedPopulate.countDown()
            assertEquals("authoritative-value", futB.get(5, TimeUnit.SECONDS))

            assertEquals("Loader MUST execute strictly once across miss-before-register race", 1, loaderCalls.get())
            assertEquals(1L, cache.stats().misses)
            assertEquals(1L, cache.stats().hits)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun logicalTodayRefreshesAfterMidnightBeforeTheRollover() {
        // 02:30 on 15 Jan: the calendar date is the 15th, the logical day (rolls at 04:00) is still the 14th.
        val cache = CoreReadCache(maxEntries = 16, maxApproxBytes = 64 * 1024L)
        val nowMs = AtomicLong(1_768_444_200_000L) // 2026-01-15T02:30:00Z
        CoreReadCache.resetProvidersForTest()
        CoreReadCache.revisionProvider = { 42L }
        CoreReadCache.zoneProvider = { "UTC" }
        CoreReadCache.dayBoundaryProvider = { "2026-01-15" }
        CoreReadCache.clockMillisProvider = { nowMs.get() }

        var effort = 10.0
        val loads = AtomicInteger(0)
        fun read(day: String): CoreRead.Day? = CoreRead.dayCached(day, cache) {
            loads.incrementAndGet()
            CoreRead.Day(
                day = day, charge = null, effort = effort, rest = null, sleepMinutes = 420.0, deepMinutes = null,
                remMinutes = null, lightMinutes = null, efficiency = null, restingHr = null, hrv = null,
                respRate = null, spo2 = null, skinTempDev = null, steps = null, sleepSettled = true,
            )
        }

        assertEquals(10.0, read("2026-01-14")?.effort)
        effort = 11.0
        nowMs.addAndGet(CoreRead.TIME_SENSITIVE_DAY_TTL_MS + 1)
        assertEquals("the logical today (the 14th) expires on the 60 s rule like the series", 11.0, read("2026-01-14")?.effort)
        assertEquals(2, loads.get())
        assertTrue(CoreRead.includesLogicalToday("2026-01-14"))
        assertTrue(CoreRead.includesLogicalToday("2026-01-15"))
        assertFalse(CoreRead.includesLogicalToday("2026-01-12"))
    }

    @Test
    fun unsettledSleepDayAndProvenanceExpireWithClockAdvanceAtConstantRevision() {
        val cache = CoreReadCache(maxEntries = 16, maxApproxBytes = 64 * 1024L)
        val nowMs = AtomicLong(1_768_435_200_000L) // 2026-01-15T00:00:00Z
        CoreReadCache.resetProvidersForTest()
        CoreReadCache.revisionProvider = { 42L } // CONSTANT revision!
        CoreReadCache.zoneProvider = { "UTC" }
        CoreReadCache.dayBoundaryProvider = { "2026-01-15" }
        CoreReadCache.clockMillisProvider = { nowMs.get() }

        var settledNow = false
        val dayLoads = AtomicInteger(0)
        fun readToday(): CoreRead.Day? = CoreRead.dayCached("2026-01-15", cache) {
            dayLoads.incrementAndGet()
            CoreRead.Day(
                day = "2026-01-15",
                charge = if (settledNow) 82.0 else null,
                effort = null, rest = null, sleepMinutes = 420.0, deepMinutes = null, remMinutes = null,
                lightMinutes = null, efficiency = null, restingHr = null, hrv = null, respRate = null,
                spo2 = null, skinTempDev = null, steps = null,
                sleepSettled = settledNow,
            )
        }

        // First read at T+0 -> unsettled, cached within TTL
        assertEquals(false, readToday()?.sleepSettled)
        assertEquals(false, readToday()?.sleepSettled)
        assertEquals("Warm replay within TTL must hit cache", 1, dayLoads.get())

        // Advance clock by 45 minutes with dataRevision STILL 42L -> settledness transitions without revision bump!
        settledNow = true
        nowMs.addAndGet(45L * 60_000L)
        val refreshed = readToday()
        assertEquals("sleepSettled must not stay stale across T+45m at constant revision", true, refreshed?.sleepSettled)
        assertEquals(82.0, refreshed?.charge)
        assertEquals(2, dayLoads.get())

        // Provenance: unsettled reason also expires with clock advance at constant revision
        var provReason = "sleep_unsettled"
        val provLoads = AtomicInteger(0)
        fun readProv(): ChargeProvenance? = CoreChargeProvenance.forDayCached("2026-01-15", cache) {
            provLoads.incrementAndGet()
            ChargeProvenance(
                day = "2026-01-15", state = if (provReason == "ok") "scored" else "none",
                modelVersion = "v5.4", modelOrdinal = 1, constantsFingerprint = "fp",
                scoreRaw = if (provReason == "ok") 82.0 else null, preCapRaw = null,
                displayInt = if (provReason == "ok") 82 else null, band = null,
                reason = provReason, reasonCode = 0, reasonDetail = null,
                confidence = "high", confidenceCode = 3, lowCausesMask = 0, lowCauses = emptyList(),
                flagsMask = 0, flags = emptyList(), compositeZ = null, anchorDay = "2026-01-15",
                hrvEpochDay = null, recoveryEpochDay = null, evidence = ChargeEvidence.EMPTY,
                terms = emptyList(), challengers = null, recalSnapshot = null,
            )
        }
        assertEquals("sleep_unsettled", readProv()?.reason)
        assertEquals(1, provLoads.get())
        provReason = "ok"
        nowMs.addAndGet(45L * 60_000L)
        assertEquals("ok", readProv()?.reason)
        assertEquals(2, provLoads.get())
    }

    @Test
    fun habitualMidsleepAndRecentDaysMergedRefreshOnDayRolloverAtConstantRevision() = runTest {
        val sleepCalls = AtomicInteger(0)
        val seenWindows = mutableListOf<Pair<Long, Long>>()
        val dailyCalls = AtomicInteger(0)
        val seenCutoffs = mutableListOf<String>()
        val localMidnight = java.time.LocalDate.of(2026, 1, 15)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toEpochSecond()
        var nowSec = localMidnight + 3_600L // 01:00 local

        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "pairedDevices" -> emptyList<Any>()
                "sleepSessions" -> {
                    sleepCalls.incrementAndGet()
                    seenWindows.add((args[1] as Long) to (args[2] as Long))
                    emptyList<SleepSession>()
                }
                "dailyMetricsRange" -> {
                    if (args[0] == "my-whoop") {
                        dailyCalls.incrementAndGet()
                        seenCutoffs.add(args[1] as String)
                    }
                    emptyList<DailyMetric>()
                }
                "editedSleepSessions" -> emptyList<SleepSession>()
                else -> throw UnsupportedOperationException("Unexpected DAO call: ${method.name}")
            }
        } as WhoopDao

        val repo = WhoopRepository(dao).apply {
            revisionProvider = { 7L } // CONSTANT revision!
            clockSeconds = { nowSec }
        }

        // Same local day at 01:00 and 22:00 -> cache HIT (local-day aligned window!)
        repo.habitualMidsleepSec("my-whoop", days = 30)
        val sleepCallsDay1 = sleepCalls.get()
        repo.recentDaysMergedSnapshot("my-whoop")
        assertEquals(1, dailyCalls.get())

        nowSec = localMidnight + 22 * 3_600L // same local day (22:00 local)
        repo.habitualMidsleepSec("my-whoop", days = 30)
        assertEquals("Same local day must stay cached for habitualMidsleepSec", sleepCallsDay1, sleepCalls.get())
        repo.recentDaysMergedSnapshot("my-whoop")
        assertEquals("Same local day must stay cached for recentDaysMergedSnapshot", 1, dailyCalls.get())

        // Roll clock forward into next local day with dataRevision STILL 7L -> MUST refresh both!
        nowSec = localMidnight + 26 * 3_600L // 02:00 local next day
        repo.habitualMidsleepSec("my-whoop", days = 30)
        assertEquals("Day rollover must refresh habitualMidsleepSec at constant revision", sleepCallsDay1 * 2, sleepCalls.get())
        assertNotEquals("Aligned (lo, hi) window must advance across day rollover", seenWindows.first(), seenWindows.last())

        repo.recentDaysMergedSnapshot("my-whoop")
        assertEquals("Day rollover must refresh recentDaysMergedSnapshot at constant revision", 2, dailyCalls.get())
        assertNotEquals("Cutoff day must advance across day rollover", seenCutoffs[0], seenCutoffs[1])
    }
}
