package com.noop.ui.trends

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import com.noop.core.runCatchingCancellable
import com.noop.data.GoldenSnapshot
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.time.LocalDate
import java.time.ZoneId

/** The fixture shell's Trends door, so a test can tell the real Door 3 is mounted over a golden file. */
const val DOOR3_FIXTURE_TAG = "door3_fixture_trends"

/**
 * Door 3 · Trends over one golden snapshot: the unified Exposure × Physiology composite (21d / 90d), Aligned Nights on
 * any compound, Matched Nights, Program Rollups (with the weight Δ) and Bloodwork × Exposure, every number read from
 * the file through `TrendsHistory.fromGolden` and `ExposurePhysiologyModel.fromGolden`. Nothing is recomputed and
 * nothing is written; the Vault link is inert in a fixture process.
 */
@Composable
fun TrendsFixtureScreen(snapshot: GoldenSnapshot, modifier: Modifier = Modifier) {
    val dates = rememberGooseDateFormats()
    val tokens = GooseTheme.tokens
    var days by rememberSaveable(snapshot.fixtureId) { mutableStateOf(ExposurePhysiologyModel.windows.first()) }
    var compound by rememberSaveable(snapshot.fixtureId) { mutableStateOf<String?>(null) }
    var nights by remember(snapshot) { mutableStateOf<Map<String, TrendsDoseNights>>(emptyMap()) }
    LaunchedEffect(snapshot) {
        val doses = snapshot.today.doseMarks.map { it.compoundId to it.takenAtEpochSec }
        nights = runCatchingCancellable {
            TrendsNights.load(doses, emptyList(), LocalDate.parse(snapshot.biologicalDay), ZoneId.of(snapshot.timeZoneId))
        }.getOrDefault(emptyMap())
    }
    val history = remember(snapshot, nights) { TrendsHistory.fromGolden(snapshot, nights.mapValues { it.value.days }) }
    val model = remember(snapshot, history, days) {
        ExposurePhysiologyModel.fromGolden(snapshot.trends, days, history.compounds, history.calibration.isCalibrated)
    }
    val selected = compound?.takeIf { it in history.compounds } ?: history.compounds.firstOrNull()
    val matched = remember(model, selected, history) { MatchedNightsReading(model, selected, history.calibration, selected?.let(history::nightDays)) }
    val rollups = remember(history) { history.programRollups.map(::ProgramRollupReading) }
    val bloodwork = remember(history) { history.biomarkerDeltas.map { BloodworkReading(it, history) } }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = GooseSpacing.S12).testTag(DOOR3_FIXTURE_TAG),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            CoreText("Trends", size = 22, weight = FontWeight.SemiBold)
            CoreText(snapshot.calibration.progressDescriptor, size = 13, color = tokens.contentSecondary)
        }
        ExposurePhysiologyInstrument(model = model, dates = dates, onSelectWindow = { days = it })
        Column(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
        ) {
            AlignedNightsInstrument(history = history, selected = selected, onSelect = { compound = it }, dates = dates)
            MatchedNightsInstrument(matched)
            ProgramRollupsInstrument(rollups, dates)
            BloodworkExposureInstrument(bloodwork, dates)
        }
    }
}
