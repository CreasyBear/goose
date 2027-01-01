package com.noop.ui.today

import java.time.LocalDate
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseException
import com.noop.core.CoreGooseWire
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The only place Today runs without Swift: a process where `libNoopCore.so` is not loaded (JVM unit tests). The loader
 * answers null, so the hero keeps `TodayTimeStreamEngine.computeProjection` (pinned against Swift's numbers by
 * [TodayCoreStreamParityTest]); the façade itself refuses rather than answering something made up.
 */
@RunWith(RobolectricTestRunner::class)
class TodayCoreFallbackTest {
    private val start = 1_773_100_800L
    private val doses = listOf(
        PkDoseInput("c1", ClinicalCatalog.CAFFEINE.id, DoseQuantity(95.0, DoseUnit.MG), start + 8 * 3_600L),
    )

    @Test
    fun withoutTheNativeCoreTheLoaderAnswersNullAndTheFacadeRefuses() = runBlocking {
        assertFalse(CoreGoose.available)
        assertNull(
            TodayCoreStream.load(LocalDate.of(2026, 3, 10), start + 36_000L, null, doses, emptyMap(), emptyList(), emptyList(), null, null, ZoneId.of("UTC")),
        )
        val input = TodayCoreStream.buildInputs(LocalDate.of(2026, 3, 10), start + 36_000L, null, doses, emptyMap(), emptyList(), emptyList(), null, null, CoreGooseWire.ZoneRecord.UTC)
        try {
            CoreGoose.todayCore(input)
            fail("todayCore answered without a native core")
        } catch (expected: CoreGooseException) {
        }
    }
}
