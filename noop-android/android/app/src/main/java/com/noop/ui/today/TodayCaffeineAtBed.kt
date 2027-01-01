package com.noop.ui.today

import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.pk.PkCaffeineOnBoard
import com.noop.core.runCatchingCancellable
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import java.time.LocalDate
import java.time.ZoneId

/**
 * How much caffeine reaches bed on one day, and whether that is worth printing.
 *
 * Both doors print this number — Today's dial footer and the Doses `Now` headline — and both take it from the same
 * field of the same answer, `goose.todayCore`'s `caffeineAtBedtimeMg`, solved at the bedtime the core resolved. Where
 * there is no Core answer (Sample Mode) both fall back to the same Kotlin function
 * over the same doses and meals, [TodayTimeStreamEngine.evaluateCaffeineAtEpochMg]. This file is where that choice is
 * written once, instead of once per door.
 */
internal data class TodayAtBed(
    /** `goose.todayCore`'s caffeine at bed, or the Kotlin fallback's, in mg. */
    val mgAtBed: Double,
    /** The bedtime it was solved at: the core's resolved one, else the day window's. */
    val bedtimeEpochSec: Long,
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    /** One raw series per compound over the day window; empty without a Core answer. */
    val channels: List<JournalPage.DayChannel>,
    /** True when tonight is still open: honesty guard suppresses numeric bedtime mg estimates. */
    val isNightOpen: Boolean = false,
) {
    /**
     * Whether the at-bed clause is drawn: at least half a milligram remains at bedtime, and tonight is closed.
     *
     * The same rule on both phones and on both doors (the iPhone's `caffeineLine` takes the same floor). A dose
     * logged today is not a reason on its own: a milligram of caffeine at 09:00 is nothing at bed, and printing
     * `0 mg at bed` for it is what the iPhone's own review removed.
     */
    val showsLine: Boolean get() = !isNightOpen && mgAtBed.isFinite() && mgAtBed >= TodayCaffeineAtBed.CAFFEINE_CARRYOVER_MIN_MG

    /** Honest display amount for bedtime caffeine (`— mg` whenever open or below floor). */
    val displayAmountText: String
        get() = if (showsLine) "${TodayDialLogic.atBedMilligrams(mgAtBed)} mg" else "— mg"

    /** Honest compact badge text (`Bed · — mg` whenever open or below floor). */
    val displayBadgeText: String
        get() = "Bed · $displayAmountText"
}

internal object TodayCaffeineAtBed {
    /**
     * The one floor the at-bed clause is gated on, in mg. `PkSnapshotLoader` uses the same value to decide whether
     * the day has a carry-over assessment at all (`PkSnapshotLoader.CAFFEINE_CARRYOVER_MIN_MG`).
     */
    const val CAFFEINE_CARRYOVER_MIN_MG: Double = 0.5

    /**
     * The day's at-bed answer: [core]'s when the Core answered for this day, and Kotlin's only where there is no
     * Core to ask.
     *
     * **A failed live call shows no numbers.** With [isSample] false and no [core] answer this returns null, and
     * both doors draw nothing where the number would be: the Doses `Now` hero is not drawn at all
     * (`JournalPage.bedHero` has no `dayCore` to read) and Today's footer leaves its at-bed clause out. Falling back
     * to Kotlin there would print a second engine's milligrams and bed clock under a page whose deck and chart are
     * already empty, which is exactly what the rule forbids.
     *
     * The Kotlin branch therefore serves **Sample Mode only**. The golden fixture door never reaches this function:
     * `JournalSources.fromGolden` fills `JournalPage.DayCore` from the file itself.
     *
     * Pure: [pk] is the day's snapshot the caller already loaded and [core] the answer it already has, so this adds
     * no store read and no JNI call of its own.
     */
    fun forDay(
        day: LocalDate,
        zone: ZoneId,
        pk: Pk24hSnapshot,
        core: TodayCoreBase?,
        isSample: Boolean,
        isNightOpen: Boolean = false,
    ): TodayAtBed? {
        val answered = core?.core
        if (answered != null) {
            val dayCore = JournalSources.dayCore(answered)
            return TodayAtBed(
                mgAtBed = dayCore.caffeineAtBedtimeMg,
                bedtimeEpochSec = dayCore.bedtimeEpochSec,
                windowStartEpochSec = dayCore.windowStartEpochSec,
                windowEndEpochSec = dayCore.windowEndEpochSec,
                channels = dayCore.channels,
                isNightOpen = isNightOpen,
            )
        }
        // Live, with no answer: no numbers at all. The page's deck and chart are already empty here.
        if (!isSample) return null
        // Sample Mode's own engine, the one Today's dial prints from there (`TodayPresenter`'s projection): the same
        // merged doses, the same meals, the same resolved bedtime and the same caffeine spec, so the two doors agree.
        return runCatchingCancellable {
            val window = BiologicalDayWindow.of(day, zone)
            val bedtime = window.resolveBedtime(pk.plannedBedtimeEpochSec, zone)
            val mgAtBed = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(
                doses = TodayCoreStream.mergeDoses(
                    pk.todayDoses.map { it.toPkDoseInput() },
                    pk.doseInputsByCompoundId.values.flatten(),
                ),
                mealEpochsSec = pk.mealEpochsSec,
                evalEpochSec = bedtime,
                caffeine = PkCaffeineOnBoard.specIn(pk.allCompounds),
            )
            TodayAtBed(mgAtBed, bedtime, window.startEpochSec, window.endEpochSec, channels = emptyList())
        }.getOrNull()
    }
}
