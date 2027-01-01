package com.noop.ui.biohack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.closedOn
import com.noop.biohack.format.count
import com.noop.biohack.format.leftValue
import com.noop.biohack.format.siteNext
import com.noop.biohack.format.useBy
import com.noop.biohack.format.vialListed
import com.noop.biohack.pk.Route
import com.noop.data.JournalStore
import com.noop.domain.logicalDay
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseAmountBar
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseCompoundMark
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseReadingChevron
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseTrackWidth
import com.noop.ui.designsystem.components.gooseRowPress
import com.noop.ui.designsystem.components.isDrawn
import com.noop.ui.presenter.DoseSites
import com.noop.ui.presenter.LogDoseReads
import com.noop.ui.presenter.StoredVial
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.presenter.VialsRead
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.valueOrNull
import com.noop.ui.today.TodayLevels
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One vial as the list writes it. The twin of `VialLine` on the iPhone. */
internal class VialLine(vial: StoredVial, read: VialsRead, zone: ZoneId) {
    private val today: LocalDate = day(read.now, zone)
    private val spec = read.spec(vial.compoundId)
    private val supply = read.supplies[vial.id]
    private val compound: String = spec?.name ?: UNKNOWN_COMPOUND
    private val isMixed = supply?.strength != null

    val id: String = vial.id
    val name: String = vial.label
    val mark: GooseMark = TodayLevels.mark(vial.compoundId, spec)
    val left: Double? = vial.remainingAmount.takeIf { vial.unit != null }
    val full: Double? = vial.initialAmount.takeIf { vial.unit != null }
    val shown: GooseShown = vial.unit?.let { GooseShown.Value(GooseFormatter.leftValue(vial.remainingAmount, vial.initialAmount, it)) }
        ?: GooseShown.Missing(GooseMissing.NotLoaded)

    /** The line under a vial with no water says that it is not mixed. */
    val detail: String = if (isMixed) GooseFormatter.vialListed(compound, vial.reconstitutedAtEpochSec?.let { day(it, zone) }, today) else compound

    /** One dose with its draw. Two programs with two doses have a line each. */
    val draws: List<String>

    /** What to look at before drawing: `More than one syringe`. */
    val problem: String?

    /** How much longer it gives doses, or why it gives none. */
    val limit: String?
    val tone: GooseTone

    /** Beside a count that Goose cannot be sure of. */
    val doubt: String? = MAY_BE_OFF.takeIf { vial.note == "mayBeOff" }

    init {
        val doses = supply?.doses(vial.label).orEmpty()
        fun words(at: Int): String? = doses.getOrNull(at)?.let { (dose, draw) -> draw.detail(dose?.let { GooseFormatter.amount(it.amount, it.unit) }) }
        val lastDay = vial.lastDay
        when {
            !isMixed -> {
                draws = emptyList()
                problem = null
                limit = words(0)
                tone = GooseTone.None
            }
            vial.id in read.expired && lastDay != null -> {
                draws = emptyList()
                problem = null
                limit = GooseFormatter.dosesLeft(0, lastDay, today)
                tone = GooseTone.Low
            }
            !vial.isActiveDraw -> {
                draws = emptyList()
                problem = null
                limit = vial.closedAtEpochSec?.let { GooseFormatter.closedOn(day(it, zone), today) } ?: "Closed"
                tone = GooseTone.None
            }
            else -> {
                draws = doses.indices.mapNotNull(::words).distinct()
                problem = doses.firstNotNullOfOrNull { it.second.problem }
                limit = supply?.dosesLeft?.let { GooseFormatter.dosesLeft(it.count, it.useBy, today) } ?: lastDay?.let { GooseFormatter.useBy(it, today) }
                tone = if (vial.id in read.low) GooseTone.Middle else GooseTone.None
            }
        }
    }

    companion object {
        /** The same words on both phones. The core says that a dose is not counted, and not how many. */
        const val MAY_BE_OFF = "This count may be too high: a dose was taken from this vial, and nobody knows how much."

        /** For a compound that nobody has a name for, as `CompoundName.unknown` in the core. */
        const val UNKNOWN_COMPOUND = "Unknown compound"

        fun day(moment: Long, zone: ZoneId): LocalDate = logicalDay(Instant.ofEpochSecond(moment), zone)
    }
}

private sealed interface VialItem {
    val id: String

    data class Vial(val line: VialLine) : VialItem { override val id: String get() = line.id }
    data class Loading(override val id: String) : VialItem
    data class NotLoaded(override val id: String) : VialItem
}

/**
 * The vials: page type 5. In use, the one to use first on top, then those that give no dose now, each with the reason. A vial opens its
 * form. Which vial a dose comes from is chosen with the dose, never here. The twin of `VialsPage.swift`.
 */
@Composable
internal fun VialsPage(back: () -> Unit, openRecipes: () -> Unit, openCompounds: () -> Unit) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val doses by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val journal by JournalStore.coreDataRevisions.collectAsStateWithLifecycle()
    var tries by remember { mutableIntStateOf(0) }
    val readState = remember { mutableStateOf<RecoveryRead<VialsRead>>(RecoveryRead.Loading) }
    LaunchedEffect(zone, doses, journal, tries) { readState.value = RecoveryRead.of { SupplyReads.vials(context, zone) } }
    // The one the core suggests for an injection under the skin, and when each was used, whatever was in the needle.
    val sitesState = remember { mutableStateOf<RecoveryRead<DoseSites>>(RecoveryRead.Loading) }
    LaunchedEffect(zone, doses) { sitesState.value = RecoveryRead.of { LogDoseReads.sites(context, zone, Route.SUBCUTANEOUS) } }

    val currentRead: RecoveryRead<VialsRead> = readState.value
    val currentSites: RecoveryRead<DoseSites> = sitesState.value
    VialsPageContent(
        vials = currentRead.valueOrNull(),
        hasFailed = currentRead is RecoveryRead.NotLoaded,
        sitesRead = currentSites.valueOrNull(),
        sitesFailed = currentSites is RecoveryRead.NotLoaded,
        retry = {
            readState.value = RecoveryRead.Loading
            tries++
        },
        zone = zone,
        back = back,
        openRecipes = openRecipes,
        openCompounds = openCompounds,
    )
}

@Composable
private fun VialsPageContent(
    vials: VialsRead?,
    hasFailed: Boolean,
    sitesRead: DoseSites?,
    sitesFailed: Boolean,
    retry: () -> Unit,
    zone: ZoneId,
    back: () -> Unit,
    openRecipes: () -> Unit,
    openCompounds: () -> Unit,
) {
    var showsSites by rememberSaveable { mutableStateOf(false) }
    // The id of the vial whose form is open, and an empty one for a new vial.
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val add = GooseAction("Add vial", enabled = vials?.canChange(context) == true) {
        if (vials?.canChange(context) == true) opened = ""
    }

    GooseLibraryPage(
        header = GooseHeader(
            title = "Vials", back = GooseAction("Back", run = back),
            trailing = GooseHeaderTrailing.Action(add, GooseIcon.Plus),
        ),
        groups = groups(vials, hasFailed, zone), key = { it.id }, modifier = Modifier.testTag("screen.vialBench"),
        card = if (!hasFailed) null else {
            {
                GooseCard(
                    title = "Your vials did not load", lines = listOf("Goose could not read them from the phone. No vial or dose was changed."),
                    buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
                )
            }
        },
        empty = if (vials?.lots?.isEmpty() != true) null else {
            {
                GooseEmptyState(
                    "No vials yet", "A vial gives each injection its draw, and says how many doses are left.", Modifier.testTag("vialBench.empty"),
                    button = add,
                )
            }
        },
        related = listOf(
            GooseSection("Related") {
                GooseListRow(
                    title = "Recipes", kind = GooseRowKind.Link(vials?.let { data: VialsRead -> if (data.recipes == 0) "None" else GooseFormatter.count(data.recipes) }),
                    modifier = Modifier.testTag("vialBench.recipes"), open = openRecipes,
                )
                GooseListRow(
                    title = "All compounds", kind = GooseRowKind.Link(vials?.let { data: VialsRead -> GooseFormatter.count(data.offered) }),
                    modifier = Modifier.testTag("vialBench.compounds"), open = openCompounds,
                )
                GooseListRow(
                    title = "Sites", kind = GooseRowKind.Link(sitesRead?.suggested?.let { GooseFormatter.siteNext(it) }),
                    modifier = Modifier.testTag("vialBench.sites"), open = { showsSites = true },
                )
            },
        ),
    ) { item ->
        when (item) {
            is VialItem.Loading -> GooseListRow(title = "Vial", kind = GooseRowKind.Reading(GooseShown.Loading))
            is VialItem.NotLoaded -> GooseListRow(title = "Vials", kind = GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded)))
            is VialItem.Vial -> VialRow(item.line) { opened = item.id }
        }
    }

    OpenVialForm(vials, opened) { opened = null }
    if (showsSites) SitesSheet(sitesRead, sitesFailed, logicalDayNow(zone)) { showsSites = false }
}

@Composable
private fun OpenVialForm(vials: VialsRead?, opened: String?, close: () -> Unit) {
    val read: VialsRead = vials ?: return
    val id = opened ?: return
    // Only an explicit Add can open a blank draft. A missing stored vial never becomes a new one.
    val vial: StoredVial? = if (id.isEmpty()) {
        if (!read.canChange(LocalContext.current)) return
        null
    } else {
        read.lots.firstOrNull { it.id == id } ?: return
    }
    key(read.generation, read.readOnly) {
        VialForm(vial, vial?.compoundId, read, close)
    }
}

private fun groups(vials: VialsRead?, hasFailed: Boolean, zone: ZoneId): List<GooseLibraryGroup<VialItem>> {
    if (vials == null) {
        fun rows(group: String): List<VialItem> =
            if (hasFailed) listOf(VialItem.NotLoaded(group)) else listOf(VialItem.Loading("${group}1"), VialItem.Loading("${group}2"))
        return listOf(GooseLibraryGroup("In use", items = rows("open")), GooseLibraryGroup("Not in use", items = rows("rest")))
    }
    if (vials.lots.isEmpty()) return emptyList()
    fun items(lots: List<StoredVial>): List<VialItem> = lots.map { VialItem.Vial(VialLine(it, vials, zone)) }
    val openRank = vials.open.withIndex().associate { (index, id) -> id to index }
    val compoundOrder = mutableMapOf<String, Pair<String, String>>()
    for (lot in vials.lots) {
        if (lot.id !in openRank) continue
        val key = TodayLevels.canonical(lot.compoundId)
        val pair = lot.label to lot.id
        val best = compoundOrder[key]
        if (best == null || compareValuesBy(pair, best, { it.first }, { it.second }) < 0) compoundOrder[key] = pair
    }
    val open = vials.lots.filter { it.id in openRank }.sortedWith { a, b ->
        val keyA = TodayLevels.canonical(a.compoundId)
        val keyB = TodayLevels.canonical(b.compoundId)
        if (keyA != keyB) {
            val pairA = compoundOrder[keyA] ?: (a.label to a.id)
            val pairB = compoundOrder[keyB] ?: (b.label to b.id)
            compareValuesBy(pairA, pairB, { it.first }, { it.second })
        } else {
            (openRank[a.id] ?: Int.MAX_VALUE).compareTo(openRank[b.id] ?: Int.MAX_VALUE)
        }
    }
    val rest = vials.lots.filter { it.id !in openRank }
    val note: (@Composable () -> Unit)? = if (open.isNotEmpty()) null else ({ GooseText("No vial can give a dose now.", GooseType.Detail) })
    return listOfNotNull(
        GooseLibraryGroup(
            "In use", count = open.size.takeIf { it > 0 }, items = items(open),
            note = note,
        ),
        if (rest.isEmpty()) null else GooseLibraryGroup("Not in use", count = rest.size, items = items(rest)),
    )
}

/**
 * A vial row on the Vials page (`26-vials.png`): line 1 holds the vial name and left readout, line 2 spans full width with the compound
 * mark before the compound/mixing detail so long names fit on one line, followed by the full-width bar and draw/limit lines.
 */
@Composable
private fun VialRow(line: VialLine, open: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("vialBench.vial.${line.id}")
            .clickable(source, indication = null, role = Role.Button, onClick = open)
            .gooseRowPress(source, inSheet = false)
            .padding(top = GooseSpacing.S12, bottom = GooseSpacing.S16),
    ) {
        VialHeadingLine(line.name, line.shown)
        Row(
            Modifier.padding(top = GooseSpacing.S4),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (line.mark.isDrawn) GooseCompoundMark(line.mark)
            GooseText(line.detail, GooseType.Detail)
        }
        if (line.shown is GooseShown.Missing) {
            GooseText(line.shown.reason.text, GooseType.Detail)
        }
        Column(Modifier.fillMaxWidth().padding(top = GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            GooseAmountBar(
                part = line.left, whole = line.full, wholeName = "the full vial",
                modifier = Modifier.clearAndSetSemantics {}, width = GooseTrackWidth.Full,
            )
            Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                line.draws.forEach { GooseText(it, GooseType.Body, color = GooseTheme.tokens.textPrimary) }
                line.problem?.let { SupplyDotLine(it, GooseTone.Middle) }
                line.limit?.let { SupplyDotLine(it, line.tone) }
                line.doubt?.let { SupplyDotLine(it, GooseTone.Middle, Modifier.testTag("vialBench.countNote")) }
            }
        }
    }
}

@Composable
private fun VialHeadingLine(name: String, shown: GooseShown) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            GooseText(name, GooseType.RowTitle)
            when (shown) {
                is GooseShown.Value -> GooseText(shown.readout, GooseType.Value)
                is GooseShown.Missing ->
                    GooseText(GooseFormatter.noValue, GooseType.Value, Modifier.clearAndSetSemantics {}, color = GooseTheme.tokens.textTertiary)
                GooseShown.Loading -> GoosePlaceholder(width = 56.dp)
            }
            GooseReadingChevron(opens = true)
        },
    ) { parts, constraints ->
        val gap = GooseSpacing.S12.roundToPx()
        val chevronGap = GooseSpacing.S4.roundToPx()
        val below = GooseSpacing.S8.roundToPx()
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val loose = Constraints(maxWidth = width)
        val chevronBox = parts[2].measure(loose)
        val nameIntrinsic = parts[0].maxIntrinsicWidth(Constraints.Infinity)
        val valueIntrinsic = parts[1].maxIntrinsicWidth(Constraints.Infinity)
        val fitsBeside = constraints.hasBoundedWidth &&
            nameIntrinsic + gap + valueIntrinsic + chevronGap + chevronBox.width <= width
        if (fitsBeside) {
            val valueBox = parts[1].measure(loose)
            val nameRoom = (width - valueBox.width - chevronGap - chevronBox.width - gap).coerceAtLeast(0)
            val nameBox = parts[0].measure(Constraints(maxWidth = nameRoom))
            val height = maxOf(nameBox.height, valueBox.height, chevronBox.height)
            layout(width, height) {
                nameBox.placeRelative(0, (height - nameBox.height) / 2)
                valueBox.placeRelative(width - chevronBox.width - chevronGap - valueBox.width, (height - valueBox.height) / 2)
                chevronBox.placeRelative(width - chevronBox.width, (height - chevronBox.height) / 2)
            }
        } else {
            val textRoom = if (constraints.hasBoundedWidth) (width - chevronBox.width - gap).coerceAtLeast(0) else width
            val nameBox = parts[0].measure(Constraints(maxWidth = textRoom))
            val valueBox = parts[1].measure(Constraints(maxWidth = textRoom))
            val stackedHeight = nameBox.height + below + valueBox.height
            val height = maxOf(stackedHeight, chevronBox.height)
            val resolvedWidth = if (constraints.hasBoundedWidth) width else maxOf(nameBox.width, valueBox.width) + gap + chevronBox.width
            layout(resolvedWidth, height) {
                val top = (height - stackedHeight) / 2
                nameBox.placeRelative(0, top)
                valueBox.placeRelative(0, top + nameBox.height + below)
                chevronBox.placeRelative(resolvedWidth - chevronBox.width, (height - chevronBox.height) / 2)
            }
        }
    }
}

/** Where the last injections went, whatever was in them: all twelve sites, the one that rested longest first. It only reads. */
@Composable
private fun SitesSheet(read: DoseSites?, hasFailed: Boolean, today: LocalDate, close: () -> Unit) =
    GooseSheet(title = "Sites", dismiss = close, footer = {}, modifier = Modifier.testTag("screen.siteRotation")) {
        when {
            read == null -> GooseListRow(
                title = "Sites", inSheet = true,
                kind = GooseRowKind.Reading(if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading),
            )
            read.suggested == null -> GooseEmptyState("No sites yet", "A site is listed here once an injection is logged with one.")
            else -> GooseRows(inSheet = true) {
                siteRows(read, today).forEach { row ->
                    GooseListRow(title = GooseFormatter.site(row.code) ?: row.code, detail = row.detail, kind = GooseRowKind.Fact(), inSheet = true)
                }
            }
        }
    }
