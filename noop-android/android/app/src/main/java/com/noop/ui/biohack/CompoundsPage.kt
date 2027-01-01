package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.onBoardRow
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.presenter.CompoundsRead
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.valueOrNull
import com.noop.ui.today.TodayLevels
import java.time.ZoneId

/** A compound, or the one row that stands while the list is read and when it could not be. */
private data class CompoundItem(val spec: PkCompoundSpec?) {
    val id: String get() = spec?.id ?: "waiting"
}

/**
 * Every compound there is: page type 5. The ones the user takes or added stand first. A compound opens what Goose knows of it. The twin of
 * `CompoundsPage.swift`.
 *
 * [log] opens the Log sheet with that compound chosen there.
 */
@Composable
internal fun CompoundsPage(
    back: () -> Unit,
    log: (compoundId: String) -> Unit,
    openDoses: (compoundId: String) -> Unit,
    load: (suspend () -> CompoundsRead)? = null,
) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val revisions = SupplyReads.revisions()
    var tries by remember { mutableIntStateOf(0) }
    val readState = remember { mutableStateOf<RecoveryRead<CompoundsRead>>(RecoveryRead.Loading) }
    LaunchedEffect(zone, revisions, tries, load) {
        readState.value = RecoveryRead.of { load?.invoke() ?: SupplyReads.compounds(context, zone) }
    }

    val currentRead: RecoveryRead<CompoundsRead> = readState.value
    CompoundsPageContent(
        all = currentRead.valueOrNull(),
        hasFailed = currentRead is RecoveryRead.NotLoaded,
        retry = {
            readState.value = RecoveryRead.Loading
            tries++
        },
        zone = zone,
        back = back,
        log = log,
        openDoses = openDoses,
    )
}

@Composable
private fun CompoundsPageContent(
    all: CompoundsRead?,
    hasFailed: Boolean,
    retry: () -> Unit,
    zone: ZoneId,
    back: () -> Unit,
    log: (compoundId: String) -> Unit,
    openDoses: (compoundId: String) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    // The name that was searched for, while a new one is typed.
    var adding by rememberSaveable { mutableStateOf<String?>(null) }
    val words = search.trim()
    val today = logicalDayNow(zone)
    val groups = remember(all, words) { groups(all, words) }
    GooseLibraryPage(
        header = GooseHeader(
            title = "All compounds", back = GooseAction("Back", run = back),
            trailing = GooseHeaderTrailing.Action(GooseAction("Add compound", enabled = all != null) { adding = "" }, GooseIcon.Plus),
        ),
        groups = groups, key = { it.id }, modifier = Modifier.testTag("screen.compounds"),
        finder = if (all == null) null else {
            {
                GooseField(
                    "Search", search, { search = it }, Modifier.testTag("compounds.search"), placeholder = "Search compounds", kind = GooseFieldKind.Search,
                    onPage = true, id = "compounds.search",
                )
            }
        },
        card = if (!hasFailed) null else {
            {
                GooseCard(
                    title = "Your compounds did not load", lines = listOf("Goose could not read the compounds from the phone."),
                    buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
                )
            }
        },
        empty = if (all == null) null else {
            {
                GooseEmptyState(
                    "No compound by that name", "Add it once, and it can be logged now and found next time.", Modifier.testTag("compounds.none"),
                    button = GooseAction("Add compound") { adding = words },
                )
            }
        },
    ) { item ->
        val spec = item.spec
        if (spec == null || all == null) {
            GooseListRow(title = "Compounds", kind = GooseRowKind.Reading(if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading))
        } else {
            CompoundLibraryRow(spec, all, zone, today) { opened = spec.id }
        }
    }

    val spec = all?.compounds?.firstOrNull { it.id == opened }
    when {
        adding != null -> NewCompoundSheet(adding.orEmpty(), open = { adding = null; opened = it }) { adding = null }
        all != null && spec != null -> CompoundSheet(
            spec, all, log = { opened = null; log(spec.id) }, openDoses = { opened = null; openDoses(spec.id) },
        ) { opened = null }
    }
}

@Composable
private fun CompoundLibraryRow(
    spec: PkCompoundSpec,
    all: CompoundsRead,
    zone: ZoneId,
    today: java.time.LocalDate,
    open: () -> Unit,
) {
    val last = all.lastTaken[TodayLevels.canonical(spec.id)]?.let { VialLine.day(it, zone) }
    // Unlogged catalogue compounds in "In Goose" carry no leading mark, keeping titles flush-left.
    val mark = if (last != null) TodayLevels.mark(spec.id, spec) else null
    GooseListRow(
        title = spec.name, kind = GooseRowKind.Link(), modifier = Modifier.testTag("compounds.${spec.id}"),
        detail = GooseFormatter.onBoardRow(route = spec.defaultRoute, halfLifeHours = all.halfLife(spec), lastDose = last, zone = zone, today = today),
        mark = mark, open = open,
    )
}

private fun groups(all: CompoundsRead?, words: String): List<GooseLibraryGroup<CompoundItem>> {
    if (all == null) return listOf(GooseLibraryGroup("Compounds", items = listOf(CompoundItem(null))))
    val found = if (words.isEmpty()) all.compounds else filterCompoundsForPicker(allCompounds = all.compounds, query = words, maxResults = all.compounds.size.coerceAtLeast(1))
    fun taken(spec: PkCompoundSpec): Long? = all.lastTaken[TodayLevels.canonical(spec.id)]
    // The one taken last is on top, then those that were added and never taken.
    val (own, rest) = found.partition { taken(it) != null || it.category == PkCompoundCategory.CUSTOM }
    return listOf("Yours" to own.sortedWith(compareByDescending<PkCompoundSpec> { taken(it) ?: Long.MIN_VALUE }.thenBy { it.name }), "In Goose" to rest)
        .filter { it.second.isNotEmpty() }
        .map { (title, specs) -> GooseLibraryGroup(title, count = specs.size, items = specs.map { CompoundItem(it) }) }
}
