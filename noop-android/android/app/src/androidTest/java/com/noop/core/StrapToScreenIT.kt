package com.noop.core

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.biohack.format.GooseFormatter
import com.noop.data.DailyMetric
import com.noop.data.DeviceRow
import com.noop.data.HrSample
import com.noop.data.RrInterval
import com.noop.data.SleepSession
import com.noop.data.WhoopDatabase
import com.noop.domain.GooseLogic
import com.noop.prefs.ProfileStore
import com.noop.protocol.Crc
import com.noop.protocol.PacketType
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.today.TodayGolden
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end Strap -> Real Swift Core Scoring -> WhoopStore -> Today's page, rendered.
 *
 * 1. Replays real WHOOP 4.0 frames + live HR packets into `libgoose_core.so`, verifies persistence
 *    in `WhoopStore`, and mounts Today, asserting that its four readings render honestly (never fabricating Recovery or Sleep when no
 *    full night is banked).
 * 2. Feeds real raw strap frames, raw sleep stages, baseline RHR/HRV (ZERO pre-scored Recovery or Strain!), and raw HR trace into
 *    `WhoopStore`, runs the REAL Swift Core scoring pass (`CoreAnalysis.analyzeAndWait`), reads `CoreRead.day(...)` back, mounts Today, and
 *    asserts that the page says the EXACT Core-computed Recovery, Sleep, and Strain values.
 */
@RunWith(AndroidJUnit4::class)
class StrapToScreenIT {
    @get:Rule val compose = createComposeRule()

    companion object {
        private val processFiles: File by lazy {
            File(
                InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                "strap-to-screen-${UUID.randomUUID()}",
            ).apply { mkdirs() }
        }
        private val processDeviceId: String by lazy {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as? com.noop.NoopApplication
            app?.activeDeviceId?.takeIf { it.isNotBlank() } ?: "my-whoop"
        }
    }

    @Test
    fun strapFramesFlowThroughRealCoreIntoReadModelsAndToday() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = processFiles
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir(): File = files
        }
        assertTrue("libgoose_core.so must be loaded", CoreRuntime.available)
        CoreShadowHost.ensureStarted(isolated, processDeviceId, followActive = false)
        assertTrue("WhoopStore must be open", CoreShadowHost.running)
        CoreShadowHost.followDevices(context, processDeviceId)

        StrapNativeSession.family(whoop5 = false)
        val anchorSec = System.currentTimeMillis() / 1_000L - 120L
        val zone = ZoneOffset.UTC
        val day = LocalDate.ofInstant(Instant.ofEpochSecond(anchorSec), zone)
        val hrBefore = CoreRead.heartRate(anchorSec - 300L, anchorSec + 300L).size

        StrapNativeSession.liveFrame(frame(type = PacketType.EVENT.rawValue, cmd = 23, data = byteArrayOf()), anchorSec - 180L)
        StrapNativeSession.liveFrame(realtime(anchorSec - 120L, 58, seq = 1), anchorSec - 120L)
        StrapNativeSession.flush()
        StrapNativeSession.liveFrame(realtime(anchorSec, 124, seq = 2), anchorSec)
        StrapNativeSession.flush()

        val gravityBefore = runBlocking { StorePort.countGravity(CountGravityRequest()).requireStore().value.toLong() }
        StrapNativeSession.offloadBegin(continuedAfterRows = false)
        records.forEach { StrapNativeSession.offloadFrame(hex(it)) }
        val payload = le32(1_700_000_001) + byteArrayOf(0, 0) + le32(0) + le32(70_477) + byteArrayOf(5, 6, 7, 8)
        val end = frame(type = PacketType.METADATA.rawValue, cmd = 2, data = payload)
        StrapNativeSession.offloadFrame(end)
        StrapNativeSession.flush()
        val endData = end.copyOfRange(17, 25)
        assertTrue("History chunk must be banked in Core WhoopStore", CoreRuntime.awaitBanked(endData, 5_000L))
        var gravityDbCount = gravityBefore
        var tally = CoreRuntime.tally().orEmpty()
        var tries = 0
        while (!Regex("gravity=[1-9][0-9]*").containsMatchIn(tally) && gravityDbCount < 3L && tries < 50) {
            gravityDbCount = runBlocking { StorePort.countGravity(CountGravityRequest()).requireStore().value.toLong() }
            if (gravityDbCount >= 3L) break
            Thread.sleep(20L)
            tally = CoreRuntime.tally().orEmpty()
            tries++
        }

        CoreReadCache.shared.clear()
        val hrTrace = CoreRead.heartRate(anchorSec - 300L, anchorSec + 300L)
        android.util.Log.i("StrapToScreenIT", "after awaitBanked: running=${CoreShadowHost.running} tally='$tally' gravityBefore=$gravityBefore gravityAfter=$gravityDbCount hrBefore=$hrBefore hrAfter=${hrTrace.size} bpms=${hrTrace.map { it.bpm }}")
        val gravityOk = if (gravityBefore == 0L) {
            Regex("gravity=[1-9][0-9]*").containsMatchIn(tally) || gravityDbCount > 0L
        } else {
            // Shared fixture `records` share identical (deviceId, ts) primary keys across both methods, so SQLite upserts 3 -> 3.
            gravityDbCount >= 3L
        }
        assertTrue(
            "Gravity motion must be persisted in Core WhoopStore (got tally='$tally', gravitySample $gravityBefore -> $gravityDbCount)",
            gravityOk,
        )
        assertTrue(
            "This test must insert fresh live HR samples (hrBefore=$hrBefore, hrAfter=${hrTrace.size})",
            hrTrace.size > hrBefore,
        )
        assertTrue("Live HR samples must be readable from Core WhoopStore (got ${hrTrace.size})", hrTrace.isNotEmpty())
        assertTrue(
            "Real live HR samples (58 and 124, or Core-bucketed mean 91.0) must survive Core ingest (got ${hrTrace.map { it.bpm }})",
            hrTrace.any { it.bpm in 58.0..124.0 },
        )

        val coreDay = CoreRead.day(day.toString())
        showToday(day, zone, coreDay, now = anchorSec, storedDays = 1)
        compose.waitForIdle()
        compose.onNodeWithTag("today.dial").assertIsDisplayed()
        for (row in listOf("sleep", "strain", "hrv")) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("today.vital.$row"))
            compose.onNodeWithTag("today.vital.$row").assertIsDisplayed()
        }
        if (coreDay?.sleepMinutes == null) {
            compose.onNodeWithTag("today.vital.sleep").assertContentDescriptionContains("No sleep found", substring = true)
        }
    }

    @Test
    fun coreAnalyzesRealStrapDataAndRendersTodayRecoverySleepAndStrain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = processFiles
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir(): File = files
        }
        val deviceId = processDeviceId
        assertTrue("libgoose_core.so must be loaded", CoreRuntime.available)
        CoreShadowHost.ensureStarted(isolated, deviceId, followActive = false)
        assertTrue("WhoopStore must be open", CoreShadowHost.running)
        // Ensure CoreShadow's active device owner matches our deviceId before calling analyzeAndWait
        CoreShadowHost.followDevices(context, deviceId)

        val zone = ZoneId.systemDefault()
        val targetDay = LocalDate.now(zone).minusDays(2)
        android.util.Log.i("StrapToScreenIT", "scoring deviceId='$deviceId' targetDay='$targetDay'")
        val nightStart = targetDay.atTime(23, 0).minusDays(1).atZone(zone).toEpochSecond()
        val nightMinutes = 448L
        val nightEnd = nightStart + nightMinutes * 60L

        // 1. Real WHOOP 4.0 frames banked into Core
        StrapNativeSession.family(whoop5 = false)
        StrapNativeSession.offloadBegin(continuedAfterRows = false)
        records.forEach { StrapNativeSession.offloadFrame(hex(it)) }
        val payload = le32(1_700_000_000) + byteArrayOf(0, 0) + le32(0) + le32(70_476) + byteArrayOf(1, 2, 3, 4)
        val end = frame(type = PacketType.METADATA.rawValue, cmd = 2, data = payload)
        StrapNativeSession.offloadFrame(end)
        assertTrue("History chunk must be banked before scoring", CoreRuntime.awaitBanked(end.copyOfRange(17, 25), 5_000L))

        // 2. Seed ONLY raw strap inputs: baseline RHR/HRV (recovery=null, strain=null, sleep=null),
        //    one raw SleepSession with stagesJSON (NO recovery!), and raw HR covering night + 45m workout.
        runBlocking {
            val dao = WhoopDatabase.get(context).whoopDao()
            dao.upsertDevice(DeviceRow(id = deviceId, name = "WHOOP 4.0 · CoreScore"))

            // 11 baseline days (days -14..-4 relative to targetDay) with ONLY restingHr & avgHrv
            val baselines = (4..14).map { ago ->
                DailyMetric(
                    deviceId = "my-whoop",
                    day = targetDay.minusDays(ago.toLong()).toString(),
                    restingHr = 57 + (ago % 3),
                    avgHrv = 68.0 + (ago % 4) * 2.0,
                    recovery = null,
                    strain = null,
                    totalSleepMin = null,
                )
            }
            dao.upsertDailyMetrics(baselines)

            // Zero hand-inserted SleepSession, Recovery, or Strain! Because `owner == "my-whoop"`
            // has no stored sessions, CoreAnalysis runs the real `SleepStager.hrOnlySessions` detector
            // purely on the raw HR + R-R streams below to detect sleep, compute nocturnal RHR & RMSSD
            // HRV, score Recovery (charge), and score 0..100 Effort (converted to 0..21 Strain by
            // the page).
            val hr = ArrayList<HrSample>()
            val rr = ArrayList<RrInterval>()
            var t = nightStart
            while (t < nightEnd) {
                hr.add(HrSample(deviceId = deviceId, ts = t, bpm = 54))
                t += 30L
            }
            // Daytime ambient HR so the HR-only sleep detector sees a clear sleep->wake boundary
            var dayT = nightEnd
            val wStart = targetDay.atTime(10, 0).atZone(zone).toEpochSecond()
            val wEnd = wStart + 45 * 60L
            while (dayT < wStart) {
                hr.add(HrSample(deviceId = deviceId, ts = dayT, bpm = 76))
                dayT += 60L
            }
            var rrTs = nightStart + 10 * 60L
            val rrEnd = nightStart + 70 * 60L
            var beat = 0
            while (rrTs < rrEnd) {
                rr.add(RrInterval(deviceId = deviceId, ts = rrTs, rrMs = if (beat % 2 == 0) 1080 else 1140, seq = beat, ord = 0))
                beat++
                rrTs += 1L
            }
            t = wStart
            while (t < wEnd) {
                hr.add(HrSample(deviceId = deviceId, ts = t, bpm = 152))
                t += 30L
            }
            var postT = wEnd
            val dayEnd = targetDay.atTime(22, 0).atZone(zone).toEpochSecond()
            while (postT < dayEnd) {
                hr.add(HrSample(deviceId = deviceId, ts = postT, bpm = 74))
                postT += 60L
            }
            val heart = StorePort.insertHr(InsertHrRequest(hr.map {
                com.noop.core.HrSample(DeviceId(it.deviceId), it.ts, it.bpm, it.synced, it.recvMs)
            }, WriteClock.STRAP_CLOCK_RAW, null, null))
            assertTrue("HR insert failed: " + heart.errorOrNull(), heart is Result.Ok)
            assertEquals(hr.size, heart.requireStore().value.size)
            val beats = StorePort.insertRr(InsertRrRequest(rr.map {
                com.noop.core.RrInterval(DeviceId(it.deviceId), it.ts, it.rrMs, it.seq, it.synced, it.ord, it.srcChannel, it.tsSuspect)
            }, WriteClock.STRAP_CLOCK_RAW, null, null))
            assertTrue("RR insert failed: " + beats.errorOrNull(), beats is Result.Ok)
            assertEquals(rr.size, beats.requireStore().value.size)
        }

        // 3. Run the REAL Swift Core scoring pass off the main thread, for a body this test enters in a profile store of
        //    its own and sends the way the app does. The core keeps that body, and a pass scores with what it keeps.
        val bodyPrefs = "strap-to-screen-body-${UUID.randomUUID()}"
        val profile = ProfileStore(context.getSharedPreferences(bodyPrefs, Context.MODE_PRIVATE)).apply {
            setAge(35)
            sex = "male"
            weightKg = 78.0
            heightCm = 178.0
        }
        val executor = Executors.newSingleThreadExecutor()
        val analyzed = try {
            executor.submit<Boolean> {
                assertTrue("The core must take the entered body", CoreWearerBody.send(profile))
                CoreAnalysis.analyzeAndWait(
                    owner = deviceId,
                    profile = profile,
                    effortBanister = true,
                    sleepStagerV2 = true,
                    motionAwareWake = true,
                    deepHrvWindow = false,
                    dayCycleMode = "fixed",
                    healthspan = false,
                    rhythmAge = false,
                    extras = JSONObject().put("sleepStagerMethod", "v2").put("historyRescore", true).toString(),
                )
            }.get()
        } finally {
            executor.shutdown()
            context.deleteSharedPreferences(bodyPrefs)
        }
        assertTrue("Real Swift Core analyzeAndWait must succeed", analyzed)
        assertEquals(
            "The scores must stand on the body that was entered, with no maximum of the wearer's own",
            WearerBody(weightKg = 78.0, heightCm = 178.0, ageYears = 35, sex = "male"),
            CoreWearerBody.read(),
        )

        // 4. Read Core-computed day directly from WhoopStore (zero hand-seeded Recovery/Strain!)
        CoreReadCache.shared.clear()
        val coreDay = CoreRead.day(targetDay.toString())
        assertNotNull("Core must produce a scored day row for $targetDay", coreDay)
        coreDay!!
        android.util.Log.i(
            "StrapToScreenIT",
            "Core scored $targetDay: charge=${coreDay.charge} sleepMin=${coreDay.sleepMinutes} effort0_100=${coreDay.effort} hrv=${coreDay.hrv} rhr=${coreDay.restingHr}",
        )
        if (coreDay.charge == null) {
            val diag = runBlocking {
                val diagnostics = com.noop.data.StoreWhoopDao()
                buildString {
                    append("passLog=")
                    CoreRuntime.flushPassLog { append(it).append(" | ") }
                    append(" daily=").append(diagnostics.dailyMetricsRange(deviceId, targetDay.minusDays(8).toString(), targetDay.toString()))
                    append(" sleep=").append(diagnostics.sleepSessions(deviceId, 0L, 253402300799L, 1000))
                    append(" samples=").append(diagnostics.rawSampleCountsByDevice(0L, 253402300799L))
                }
            }
            throw AssertionError("Core must compute non-null charge (Recovery) from raw strap + baseline inputs (coreDay=$coreDay) DIAG: $diag")
        }
        assertNotNull("Core must compute non-null sleepMinutes from raw SleepSession (coreDay=$coreDay)", coreDay.sleepMinutes)
        assertNotNull("Core must compute non-null effort (0..100) from raw HR trace (coreDay=$coreDay)", coreDay.effort)
        assertTrue("Core effort must be strictly positive from the 45m 152bpm workout (got ${coreDay.effort})", coreDay.effort!! > 0.0)

        // 5. Mount Today and assert that it says the Core-computed values. The store keeps strain as 0..100, and the page says 0..21.
        val strain21 = GooseLogic.effortToWhoopStrain(coreDay.effort)!!
        assertTrue("Strain ($strain21) must be on the 0..21 scale", strain21 in 0.0..21.0 && strain21 < coreDay.effort!!)
        showToday(targetDay, zone, coreDay, now = targetDay.atTime(12, 0).atZone(zone).toEpochSecond(), storedDays = 8)
        compose.waitForIdle()

        val recovery = GooseFormatter.percent(coreDay.charge!!).spoken
        assertTrue(
            "Expected Core-scored Recovery '$recovery' rendered on screen",
            compose.onAllNodes(hasContentDescription("Recovery, $recovery", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        for ((row, said) in listOf(
            "sleep" to "Sleep, ${GooseFormatter.duration(coreDay.sleepMinutes!!).spoken}",
            "strain" to "Strain, ${GooseFormatter.strain(strain21).spoken}",
        )) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("today.vital.$row"))
            compose.onNodeWithTag("today.vital.$row").assertIsDisplayed().assertContentDescriptionContains(said, substring = true)
        }
    }

    /** Today over one day as the core read it, with nothing logged and no shell behind it. */
    private fun showToday(date: LocalDate, zone: ZoneId, day: CoreRead.Day?, now: Long, storedDays: Int) = compose.setContent {
        GooseTheme { GooseTodayScreen(TodayGolden.model(TodayGolden.ofDay(date, zone, day), zone, now, storedDays), onEvent = {}, choices = null) }
    }

    private fun frame(type: Int, cmd: Int, data: ByteArray, seq: Int = 0): ByteArray {
        val inner = byteArrayOf(type.toByte(), seq.toByte(), cmd.toByte()) + data
        val length = inner.size + 4
        val lengthBytes = byteArrayOf(length.toByte(), (length ushr 8).toByte())
        return byteArrayOf(0xAA.toByte()) + lengthBytes + byteArrayOf(Crc.crc8(lengthBytes).toByte()) +
            inner + le32(Crc.crc32(inner))
    }

    private fun le32(value: Long): ByteArray = ByteArray(4) { (value ushr (it * 8)).toByte() }
    private fun realtime(ts: Long, bpm: Int, seq: Int = 0): ByteArray = frame(
        PacketType.REALTIME_DATA.rawValue,
        (ts and 0xFF).toInt(),
        le32(ts).copyOfRange(1, 4) + byteArrayOf(0, 0, bpm.toByte(), 0),
        seq = seq,
    )
    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val records = listOf(
        "aa50000c2f190013390000140d2b6a4075010068a2010032fdbcfd98fdd3fdccfd47ffb00366064f073e06c103d3016cffa2fc87fa2ffae5fdbe03140675060c0510012dff1bfec0018f3c500500010068dc8f44",
        "aa50000c2f190014390000150d2b6a487001003ab301008dfd6afdaffda9fdaffd68fddbfb0dfc09fd77fe89fe62febffec9fe91ff0bff81ff5fff3e00d600790078ff3dff4bff801d553c5005010000d7c016b3",
        "aa50000c2f190015390000160d2b6a586b01006d8f0100a3ff94ffc4ffbcffbeff22004a009400cb0048005d006b004400d700130115013301f20088001d0031ffd9fe5eff75ff0048933c50050001008bdf2c2c",
    )
}
