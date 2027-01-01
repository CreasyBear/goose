package com.noop.ui.biohack

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.nightsCompared
import com.noop.biohack.format.nightsSoFar
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClocks
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.field.evaluateSilvermanKde
import com.noop.ui.designsystem.field.silvermanBandwidth
import com.noop.ui.designsystem.instruments.CausalDiagnosticsSpec
import com.noop.ui.designsystem.instruments.CausalKdeSeriesSpec
import com.noop.ui.designsystem.instruments.CausalPlotSpec
import com.noop.ui.designsystem.instruments.GooseCausalPlot
import com.noop.ui.journal.JournalFormat
import com.noop.ui.presenter.JournalPresenter
import com.noop.ui.recovery.RecoveryRead
import java.time.LocalDate
import java.time.ZoneId

// What Goose works out about doses and nights, on the two old pages that keep it until area 1 of F4 rebuilds them: the overlaps
// (`PkOverlapNotes`) on "Nights after doses", and how the nights with and without a dose are spread on "Levels against measurements".
// Both stood on the page of a dose. Every number is the core's. The iPhone's twins are `DosesOverlaps` and `DoseNightsDistribution`.

// ---- Overlaps ----

/** The overlaps of one day, and the hours they are drawn over. */
@Immutable
internal class DoseOverlaps(val start: Long, val end: Long, val now: Long, val zone: ZoneId, val all: List<CoreGooseWire.CoreSubstancesSnapshot.Overlap>) {
    companion object {
        suspend fun read(context: Context, day: LocalDate, zone: ZoneId): DoseOverlaps {
            val substances = checkNotNull(JournalStore.loadDosesDay(context, day, zone).coreSubstances) { "The core gave no levels for $day" }
            return DoseOverlaps(substances.riverStartEpochSec, substances.riverEndEpochSec, GooseSessionClocks.current().nowSec(), zone, substances.overlaps)
        }
    }
}

/** Each with its hours on the day. A tap opens what is known of it, and from where. A day without any has no card. */
@Composable
internal fun DoseOverlapsCard(read: RecoveryRead<DoseOverlaps>) {
    val tokens = GooseTheme.tokens
    val day = read.answer
    if (read is RecoveryRead.Loading || day != null && day.all.isEmpty()) return
    GooseSurface(
        tier = Tier.Slab, wash = if (day != null && day.all.any { day.now in it.startEpochSec..it.endEpochSec }) Wash.Active(Signal.Warning) else Wash.None,
        cornerMark = false, modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8).testTag("doses.overlaps"),
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8)) {
            Text(
                if (day == null) "Overlaps" else "Overlaps · ${day.all.size}", style = GooseType.RowTitle.copy(color = tokens.contentPrimary),
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
            )
            if (day == null) {
                Text(
                    GooseMissing.NotLoaded.text, style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                )
            } else {
                val length = (day.end - day.start).coerceAtLeast(1L).toDouble()
                fun share(moment: Long) = ((moment - day.start) / length).coerceIn(0.0, 1.0)
                for (overlap in day.all) {
                    val tint = GooseCompoundColors.tint(overlap.compoundIds.firstOrNull().orEmpty())
                    GooseRow(
                        RowSpec(
                            RowSpec.Mode.Standard, overlap.headline,
                            subtitle = GooseFormatter.timeRange(overlap.startEpochSec, overlap.endEpochSec, day.zone),
                            accessory = RowSpec.Accessory.Disclosure, action = Action("overlap_${overlap.kind}_${overlap.startEpochSec}", overlap.headline), accent = tint,
                            microTrack = RowSpec.MicroTrack.WindowSpan(
                                share(overlap.startEpochSec), share(overlap.endEpochSec), day.now.takeIf { it in day.start..day.end }?.let(::share), tint,
                            ),
                            disclosureDetail = listOf(overlap.detail, overlap.citation).filter { it.isNotBlank() }.joinToString("\n"),
                        ),
                        leading = {}, trailing = {}, send = {},
                    )
                }
            }
        }
    }
}

// ---- The nights with a dose and the nights without ----

/** How far a comparison is: the nights with a dose first, and once there are enough, those without. The twin of `ComparedNights`. */
@Immutable
internal class NightsToGo(with: Int, without: Int, needed: CoreBiohack.NightsNeeded) {
    val isShortWithout = with >= needed.with
    val have = if (isShortWithout) without else with
    val need = if (isShortWithout) needed.without else needed.with
}

internal object DoseNightsPlot {
    /** What the core says of each outcome, with its own nights. */
    fun tabs(detail: CoreBiohack.DoseDetailResponse): List<DoseImpactTab> =
        JournalPresenter.buildImpactTabs(detail.nights, detail.analysis, detail.analysisDto, detail.nightCounts)

    /** Both sides on the outcome's own scale. Null until the core has enough nights of both. */
    fun spec(tab: DoseImpactTab, needed: CoreBiohack.NightsNeeded, name: String, withColor: Color, withoutColor: Color): CausalPlotSpec? {
        val with = tab.withSamples.filter { it.isFinite() }
        val without = tab.withoutSamples.filter { it.isFinite() }
        if (!tab.adjusted.isPowered || with.isEmpty() || without.isEmpty()) return null
        val lowest = minOf(with.min(), without.min())
        val highest = maxOf(with.max(), without.max())
        val sent = tab.kde?.takeIf { it.usable }
        val grid = sent?.grid ?: run {
            val pad = maxOf(silvermanBandwidth(tab.withSamples) * 2.2f, silvermanBandwidth(tab.withoutSamples) * 2.2f, (highest - lowest) * 0.14f, 0.5f)
            FloatArray(GRID) { lowest - pad + (highest - lowest + 2 * pad) * it / (GRID - 1f) }
        }
        val withDensity = sent?.with ?: evaluateSilvermanKde(tab.withSamples, grid)
        val withoutDensity = sent?.without ?: evaluateSilvermanKde(tab.withoutSamples, grid)
        // The core's own grid is made for the nights with a dose, and a night without one can lie outside it.
        val start = minOf(grid.first(), lowest)
        val end = maxOf(grid.last(), highest)
        val sum = tab.adjusted.welch
        val unit = if (tab.metric.unit == "%") "%" else " ${tab.metric.unit}"
        val change = "${JournalFormat.signed(sum.meanDiff.toDouble())}$unit"
        fun number(value: Float) = if (value.isFinite()) JournalFormat.number(value.toDouble(), 2) else "—"
        fun place(value: Float) = "${JournalFormat.number(value.toDouble(), 0)}$unit"
        fun side(label: String, color: Color, density: FloatArray, nights: List<Float>) = CausalKdeSeriesSpec(
            label = label, color = color, kdePoints = grid.indices.map { grid[it] to density[it] }, jitterSamples = nights, median = median(nights),
        )
        val gaps = tab.gaps?.let { ", $it gaps" }.orEmpty() + tab.leftOut?.let(GooseFormatter::restOrSickAmong)?.let { ", $it" }.orEmpty()
        return CausalPlotSpec(
            id = "nights_${name}_${tab.metric.name}",
            spoken = "${tab.metric.metricLabel}, ${sum.nWith} nights after $name and ${sum.nWithout} without, difference $change",
            title = "$name · ${tab.metric.metricLabel}", calibrated = true, currentN = sum.nWith, requiredN = needed.with, withCount = sum.nWith,
            withoutCount = sum.nWithout, gapCount = tab.gaps, summaryText = "${sum.nWith} WITH · ${sum.nWithout} WITHOUT · Δ $change",
            withSeries = side("With", withColor, withDensity, with), withoutSeries = side("Without", withoutColor, withoutDensity, without),
            minX = start, maxX = end, minXLabel = place(start), maxXLabel = place(end),
            diagnostics = CausalDiagnosticsSpec(
                summaryLine = "Holm p=${chance(tab.adjusted.holmAdjustedP)}",
                windowLabel = "${DosePageReads.NIGHTS} nights$gaps, AR(1) ρ₁=${number(tab.adjusted.lag1Rho)}, VIF ${number(tab.adjusted.ar1Vif)}",
                multiplicityGuard = "Holm step-down",
            ),
        )
    }

    private fun median(values: List<Float>): Float {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2 else sorted[middle]
    }

    private fun chance(p: Double): String = when {
        !p.isFinite() -> "–"
        p < 0.001 -> "<0.001"
        else -> JournalFormat.number(p, 3)
    }

    private const val GRID = 64
}

/** One outcome at a time. With too few nights for the core there is no curve, only how far it is. */
@Composable
internal fun DoseNightsDistribution(compoundId: String, name: String, read: RecoveryRead<CoreBiohack.DoseDetailResponse>) {
    val tokens = GooseTheme.tokens
    val detail = read.answer
    val needed = detail?.nightsNeeded
    val tabs = remember(detail) { detail?.let(DoseNightsPlot::tabs).orEmpty() }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val tab = tabs.firstOrNull { it.metric.name == chosen } ?: tabs.firstOrNull()
    val withColor = GooseCompoundColors.forCompound(compoundId, tokens)
    val spec = remember(tab, needed, name, withColor, tokens) {
        if (tab == null || needed == null) null else DoseNightsPlot.spec(tab, needed, name, withColor, tokens.sigMint)
    }
    GooseSurface(
        tier = Tier.Slab, wash = Wash.None, cornerMark = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4).testTag("overlay.distribution"),
    ) {
        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            Text("Nights after a dose · $name", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
            if (detail == null || needed == null) {
                Text(
                    if (read is RecoveryRead.Loading) "Reading the nights" else GooseMissing.NotLoaded.text,
                    style = GooseType.Body.copy(color = tokens.contentSecondary),
                )
                return@Column
            }
            if (tabs.size > 1) {
                GoosePill(
                    PillSpec(PillSpec.Kind.Segmented, tabs.map { Action(it.metric.name, it.metric.tabLabel) }, selectedId = tab?.metric?.name),
                    modifier = Modifier.fillMaxWidth(), send = { event -> (event.command as? Event.Command.Select)?.optionId?.let { chosen = it } },
                )
            }
            // Every outcome has its own nights. Before there is an outcome, the one that has the most says how far it is.
            val count = detail.nightCounts.firstOrNull { it.metricKey == tab?.metric?.name } ?: detail.nightCounts.maxByOrNull { it.with }
            if (spec != null) {
                GooseCausalPlot(spec)
            } else {
                val toGo = NightsToGo(count?.with ?: 0, count?.without ?: 0, needed)
                Text(GooseFormatter.nightsCompared(toGo.need, toGo.isShortWithout), style = GooseType.Body.copy(color = tokens.contentSecondary))
                Text(GooseFormatter.nightsSoFar(toGo.have, toGo.need).text, style = GooseType.AxisTabular.copy(color = tokens.contentPrimary))
            }
            if (count != null) {
                Text(
                    listOfNotNull("${count.with} with · ${count.without} without · ${count.gaps} gaps", GooseFormatter.restOrSickAmong(count.leftOut)).joinToString(", "),
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                )
            }
        }
    }
}
