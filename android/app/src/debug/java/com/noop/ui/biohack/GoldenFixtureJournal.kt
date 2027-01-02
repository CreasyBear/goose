package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.data.GoldenSnapshot
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseDateStepper
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStrapWording
import com.noop.ui.designsystem.Signal
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import java.time.LocalDate

/**
 * Door 2 over a golden fixture, for the fixture shell's Journal door. It mounts what live Doses mounts at its root, in
 * the same order, from the file: the shared date bar, then `Now` built by the same [dosesNowItems] the live page calls
 * (the headline row with the bed number and `••• | Now | Programs`, Due now, the chart card, the on-board deck and
 * `See body response`), or `Programs` with the switch on its heading. Every number is one the Swift Core wrote into the
 * file; a fixture is read-only, so a take marks the row for this session and writes nothing, and Settings, the strap
 * pill and the date steps are inert.
 *
 * What a fixture cannot give, and what stands in its place:
 * - the chart card is live Doses' own ([DosesActiveLoad], `Today | 7 d`, from the fixture's source: `Today` from its
 *   day streams, `7 d` from its overlay). A fixture has no PK tracks, so the compound chips are its on-board compounds,
 *   the wash is the first stream on board at the fixture's bedtime, and there is no `Meals ·` line (the source carries
 *   no meals); the readout's clock is the fixture's zone in 24-hour form;
 * - the day items under `See body response` (entries, sleep onset, overlaps, the Week, 30–90, Calendar and Library
 *   doors) need the store's doses and nights: the door shows none;
 * - `Programs` opens the Vial Bench and the adherence calendar inline, where live Doses pushes them as pages.
 */
@Composable
fun JournalFixtureScreen(snapshot: GoldenSnapshot, modifier: Modifier = Modifier) {
    val src = remember(snapshot) { JournalSources.fromGolden(snapshot) }
    var mode by rememberSaveable(snapshot.fixtureId) { mutableStateOf(DOOR2_MODE_NOW) }
    var taken by remember(snapshot.fixtureId) { mutableStateOf<Set<String>>(emptySet()) }
    var day by remember(snapshot.fixtureId) { mutableStateOf<LocalDate?>(null) }
    val lines = remember(src) { JournalPage.exposureLines(src) }
    val hero = remember(src) { JournalPage.bedHero(src) }
    val week = remember(src) { JournalPage.exposureHero(src) }
    var range by rememberSaveable(snapshot.fixtureId) { mutableStateOf(JournalPage.initialRange(src)) }
    var focus by remember(snapshot.fixtureId) { mutableStateOf<Set<String>>(emptySet()) }
    val chips = remember(src) {
        src.onBoard.map { JournalPage.canonical(it.compoundId) }.distinct().map { it to JournalPage.shortName(it) }.takeIf { it.size > 1 }.orEmpty()
    }
    val controls: @Composable () -> Unit = {
        DosesHeaderControls(mode = mode, showSettings = true, onSettings = {}, onMode = { mode = it })
    }
    Column(modifier.fillMaxSize()) {
        GooseDateStepper(
            day = LocalDate.parse(snapshot.biologicalDay),
            isToday = true,
            strap = { FIXTURE_STRAP },
            onPrev = {},
            onNext = {},
            onChooseDate = {},
            onToday = {},
            onStrap = {},
            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
        )
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (mode == DOOR2_MODE_NOW) {
                dosesNowItems(
                    hero = hero,
                    status = null,
                    dueRows = JournalPage.dueRows(src, taken),
                    lines = lines,
                    emptyDay = lines.isEmpty() && week == null,
                    headerControls = controls,
                    onDue = { ev -> if (ev.command == Event.Command.Activate) taken = taken + ev.id },
                    chart = {
                        DosesActiveLoad(
                            src = src,
                            day = LocalDate.parse(snapshot.biologicalDay),
                            past = false,
                            range = range,
                            onRange = { range = it },
                            chips = chips,
                            selectedCompoundIds = focus,
                            onToggleCompound = { cid -> focus = if (focus == setOf(cid)) emptySet() else setOf(cid) },
                            meals = emptyList(),
                        )
                    },
                    emptyState = { DosesEmptyDay(LocalDate.parse(snapshot.biologicalDay)) {} },
                    onOpenCompound = {},
                    onSeeBodyResponse = {},
                    onBoardCount = JournalPage.onBoardIds(src).size,
                )
            } else {
                door2ProgramItems(JournalPage.programCards(src), headingEnd = controls, onOpenProgram = {}, onOpenStudio = {}, onOpenVialBench = {}, onOpenCalendar = {})
                item(key = "fixture_vials") { JournalVialBench(JournalPage.vialLines(src)) {} }
                item(key = "fixture_adherence") {
                    JournalAdherenceCalendar(src, JournalPage.adherenceGrid(src), day, onSelectDay = { day = it }, onLogMissed = {}, onJumpToDay = {})
                }
            }
        }
    }
}

/** The fixture shell's strap words, the same `Fixture` Today's fixture masthead prints. */
private val FIXTURE_STRAP = GooseStrapWording("Fixture", Signal.Neutral)
