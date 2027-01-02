package com.noop.ui.biohack

import com.noop.TestBleApplication
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.core.CoreBiohack
import com.noop.data.CaffeineRead
import com.noop.data.readCaffeineAtBedtime
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The confirm sheet's `AT BEDTIME` preview: the draft the wearer is confirming, run through the one caffeine engine
 * instead of a second Kotlin assessment of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class JournalCaffeinePreviewTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val day: LocalDate = LocalDate.of(2026, 3, 7)
    private val bedtime: Long = day.atTime(23, 0).atZone(zone).toEpochSecond()
    private val draft = DoseEvent(
        id = "draft-1", compoundId = "caffeine", compoundName = "Caffeine", doseMg = 100.0,
        takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(), halfLifeHours = 5.5,
    )

    /** The op's answer, as `CoreBiohack.decodeCaffeineAtBedtime` reads it. */
    private val answer: String = JSONObject()
        .put("residualMgAtBedtime", 9.359646560694186)
        .put("totalDailyMg", 100.0)
        .put("riskTier", CaffeineRiskTier.LOW.name)
        .put("hoursSinceLastDose", 8.0)
        .put("summary", "9 mg residual at bedtime · below sleep-architecture threshold")
        .put("depotMgAtBedtime", 0.25)
        .put("totalBodyMgAtBedtime", 9.609646560694186)
        .put("clearBelowCautionEpochSec", bedtime - 3_600L)
        .put("hasUnknownDose", false)
        .put("provenanceTier", PkProvenanceTier.PEER_REVIEWED_CLINICAL.name)
        .put("todayDoseCount", 1)
        .toString()

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    @Test
    fun theConfirmSheetPreviewComesFromTheCore() = runBlocking {
        var sawArgs: JSONObject? = null
        CoreBiohack.callSeam = { op, args ->
            if (op == CoreBiohack.CAFFEINE_AT_BEDTIME) {
                sawArgs = JSONObject(args)
                answer
            } else {
                null
            }
        }
        val read = readCaffeineAtBedtime(RuntimeEnvironment.getApplication(), day, zone, bedtime, listOf(draft))

        val ready = read as CaffeineRead.Ready
        assertEquals("the preview is the op's answer, not a second engine's", 9.359646560694186, ready.residualMgAtBedtime!!, 0.0)
        assertEquals(CaffeineRiskTier.LOW, ready.riskTier)

        // The draft travels as an unsaved dose, at the sheet's own planned bedtime.
        val args = requireNotNull(sawArgs) { "the sheet did not call biohack.caffeineAtBedtime" }
        assertEquals(bedtime, args.getLong("bedtimeEpochSec"))
        val extra = args.getJSONArray("extraDoses")
        assertEquals(1, extra.length())
        assertEquals("caffeine", extra.getJSONObject(0).getString("compoundId"))
        assertEquals(100.0, extra.getJSONObject(0).getDouble("amount"), 0.0)
        assertEquals(draft.takenAtEpochSec, extra.getJSONObject(0).getLong("takenAtEpochSec"))
    }

    /** A refused read is a missing block, never a zero: the sheet prints no `AT BEDTIME` section at all. */
    @Test
    fun aRefusedReadLeavesTheBlockOut() = runBlocking {
        CoreBiohack.callSeam = { _, _ -> null }
        val read = readCaffeineAtBedtime(RuntimeEnvironment.getApplication(), day, zone, bedtime, listOf(draft))
        assertEquals(CaffeineRead.Unavailable, read)
    }
}
