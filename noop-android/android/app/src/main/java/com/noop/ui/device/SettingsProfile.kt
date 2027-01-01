package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntRect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.format.GooseAge
import com.noop.biohack.format.GooseBodyEntry
import com.noop.biohack.format.GooseBodyNumber
import com.noop.biohack.format.GooseBodyUnits
import com.noop.biohack.format.GooseBodyValue
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseValueSource
import com.noop.core.BodyInCore
import com.noop.core.CoreMath
import com.noop.core.CoreReaderState
import com.noop.core.CoreWearerBody
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseFieldPair
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMenu
import com.noop.ui.designsystem.components.GooseMenuRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSettingsPage
import com.noop.ui.designsystem.components.GooseSettingsSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.designsystem.components.gooseMenuAnchor
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The same words and codes as `ProfileView.sexes`. */
private val PROFILE_SEX_OPTIONS: List<Pair<String, String>> = listOf("female" to "Female", "male" to "Male", "nonbinary" to "Other")

/** The details that open a sheet. */
internal enum class ProfileDetail { Name, Birth, Height, Weight, HeartRate }

/**
 * More, Profile: what the user told Goose about their body. Every score reads it from the core's one record, and nothing stands
 * in here for a detail nobody entered. The twin of `ProfileView.swift`. Each detail has a sheet of its own and is kept on Save.
 */
@Composable
fun GooseProfileScreen(viewModel: AppViewModel, onBack: () -> Unit, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val profile = remember(context) { ProfileStore.from(context) }
    val cycleTracking by viewModel.cycleTrackingEnabled.collectAsStateWithLifecycle()
    GooseSettingsPage(
        header = GooseHeader(title = "Profile", back = GooseAction("Back", run = onBack)),
        sections = listOf(
            GooseSettingsSection(
                "About you", note = { GooseText("Used for heart rate zones and energy burned. Stays on this phone", GooseType.Detail) },
            ) { ProfileDetails(profile, remember(context) { UnitPrefs.system(context) }) },
            GooseSettingsSection("Cycle") {
                GooseListRow(
                    title = "Cycle tracking", kind = GooseRowKind.Toggle(cycleTracking, viewModel::setCycleTrackingEnabled),
                    detail = "Cycle phase from your skin temperature, on this phone. Awareness only",
                )
            },
            GooseSettingsSection("Your day") {
                DayStartsRow()
                GooseFormatter.place(GooseSessionClocks.current().zone.id)?.let { place ->
                    GooseListRow(title = "Time zone", kind = GooseRowKind.Fact(place), detail = "Set by this phone")
                }
            },
            GooseSettingsSection("Related") {
                GooseListRow(title = "Settings", kind = GooseRowKind.Link("Units, display, privacy"), open = onOpenSettings)
            },
        ),
    )
}

/**
 * The rows of About you, and the sheet of the one that was tapped. [profile] is written on Save, and the app's listener hands it to
 * the core.
 */
@Composable
internal fun ProfileDetails(profile: ProfileStore, system: UnitSystem) {
    // The store is not observed, so the rows are read again after each change.
    var changes by remember { mutableIntStateOf(0) }
    var editing by rememberSaveable { mutableStateOf<ProfileDetail?>(null) }
    var choosesSex by remember { mutableStateOf(false) }
    var sexRow by remember { mutableStateOf(IntRect.Zero) }
    val units = if (system == UnitSystem.METRIC) GooseBodyUnits.Metric else GooseBodyUnits.Imperial
    val today = remember { GooseSessionClocks.current().capture().civilDate }

    val name = remember(changes) { profile.name }
    val born = remember(changes) { profile.dateOfBirth }
    val bornIsWorkedOut = remember(changes) { profile.birthDateIsWorkedOut }
    val sex = remember(changes) { profile.sex }
    val height = remember(changes) { profile.height }
    val weight = remember(changes) { profile.weight }
    val fromHealthConnect = remember(changes) { profile.useHealthConnectWeight && profile.weightKg != null }

    GooseListRow(title = "Name", kind = GooseRowKind.Link(name.ifEmpty { "None" }), open = { editing = ProfileDetail.Name })
    if (bornIsWorkedOut) {
        // Only an age was ever given, by the user or by a backup. The day is unknown and the year can be one off, so the row says so.
        DetailRow(
            "Date of birth", born?.let { GooseFormatter.year(it.year) }, about = "Worked out from your age. Day and month not recorded",
        ) { editing = ProfileDetail.Birth }
    } else {
        DetailRow("Date of birth", born?.let { GooseFormatter.shortDate(it, today) }) { editing = ProfileDetail.Birth }
    }
    DetailRow(
        "Sex", PROFILE_SEX_OPTIONS.firstOrNull { it.first == sex }?.second, Modifier.gooseMenuAnchor { sexRow = it },
    ) { choosesSex = true }
    DetailRow("Height", readout = height?.let { GooseFormatter.body(it, units) }) { editing = ProfileDetail.Height }
    DetailRow(
        "Weight", readout = weight?.let { GooseFormatter.body(it, units) },
        about = if (fromHealthConnect) GooseFormatter.source(GooseValueSource.HealthConnect) else null,
    ) { editing = ProfileDetail.Weight }
    Column {
        HeartRateRow(profile, changes) { editing = ProfileDetail.HeartRate }
        NotInScoresLine(profile)
    }

    if (choosesSex) {
        GooseMenu(
            rows = PROFILE_SEX_OPTIONS.map { (code, word) -> GooseMenuRow(code, word, chosen = code == sex) },
            anchor = sexRow,
            select = {
                profile.sex = it
                changes++
            },
            dismiss = { choosesSex = false },
        )
    }
    val close = { editing = null }
    fun save(write: () -> Unit) {
        write()
        changes++
    }
    when (editing) {
        ProfileDetail.Name -> NameSheet(name, save = { save { profile.name = it } }, close = close)
        ProfileDetail.Birth -> BirthSheet(
            born.takeUnless { bornIsWorkedOut }, today,
            save = { day -> save { profile.dateOfBirth = day } },
            close = close,
        )
        ProfileDetail.Height ->
            NumberSheet(GooseBodyNumber.Height, units, height, save = { save { profile.height = it } }, close = close)
        ProfileDetail.Weight -> NumberSheet(
            GooseBodyNumber.Weight, units, weight,
            save = {
                save {
                    // The user's own number takes the weight over from Health Connect.
                    profile.manualWeightOverride = true
                    profile.useHealthConnectWeight = false
                    profile.weight = it
                }
            },
            close = close,
        ) {
            val day = profile.healthConnectWeightDay?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (fromHealthConnect && day != null) {
                GooseListRow(
                    title = GooseFormatter.source(GooseValueSource.HealthConnect),
                    kind = GooseRowKind.Fact(GooseFormatter.shortDate(day, today)), inSheet = true,
                )
            }
        }
        ProfileDetail.HeartRate -> HeartRateSheet(profile, units, keep = { save { profile.hrMaxOverride = it } }, close = close)
        null -> Unit
    }
}

/** While the core does not have these details, why, and the way to send them again when that can help. */
@Composable
private fun NotInScoresLine(profile: ProfileStore) {
    val inCore by CoreWearerBody.inCore.collectAsStateWithLifecycle()
    val why = (inCore as? BodyInCore.NotYet)?.why ?: return
    val scope = rememberCoroutineScope()
    GooseProblemLine(
        why.line,
        retry = if (why == BodyInCore.Why.NotAccepted) null else GooseAction("Try again") {
            scope.launch(Dispatchers.IO) { if (CoreWearerBody.send(profile)) CoreReaderState.noteDataChanged() }
        },
    )
}

/**
 * A detail, as a [word] or as a whole [readout], or a dash that says it was never entered. [about] only where there is more to say
 * than what the user typed. [problem] and [retry] stand under the row.
 */
@Composable
private fun DetailRow(
    title: String,
    word: String? = null,
    modifier: Modifier = Modifier,
    readout: GooseReadout? = null,
    about: String? = null,
    missing: GooseShown = GooseShown.Missing(GooseMissing.NotLogged),
    problem: String? = null,
    retry: GooseAction? = null,
    open: () -> Unit,
) = GooseListRow(
    title = title,
    kind = if (word == null && readout == null) GooseRowKind.Value(missing) else GooseRowKind.Link(word, readout),
    modifier = modifier,
    detail = about,
    problem = problem,
    retry = retry,
    open = open,
)

/**
 * The user's own number, or the one the core scores with and where that is from. The app asks the core after every change and says
 * nothing when it gets no answer, so while there is none this asks as well. Then a failed read is told apart from a slow one.
 */
@Composable
private fun HeartRateRow(profile: ProfileStore, changes: Int, open: () -> Unit) {
    // Drawn again when the core has answered for a new birth date or setting.
    val answered by ProfileStore.resolvedHrMax.collectAsStateWithLifecycle()
    val own = remember(changes) { profile.hrMaxOverride.takeIf { it > 0 } }
    val resolved = remember(changes, answered) { profile.hrMaxResolved }
    var tries by remember { mutableIntStateOf(0) }
    val failed by produceState(false, resolved == null, changes, tries) {
        value = false
        if (resolved == null) {
            value = withContext(Dispatchers.IO) { runCatchingCancellable { profile.refreshHrMax() }.getOrNull() } == null
        }
    }
    val bpm = own ?: resolved?.bpm?.takeIf { it > 0 }
    DetailRow(
        "Highest heart rate", readout = bpm?.let { GooseFormatter.heartRate(it.toDouble()) },
        about = when {
            own != null || resolved == null -> null
            bpm == null -> "Enter your date of birth to get heart rate zones and strain"
            else -> sourceOf(resolved)
        },
        missing = when {
            resolved != null -> GooseShown.Missing(GooseMissing.NotLogged)
            failed -> GooseShown.Missing(GooseMissing.NotLoaded)
            else -> GooseShown.Loading
        },
        problem = NOT_READ.takeIf { failed && resolved == null },
        retry = GooseAction("Try again") { tries++ },
        open = open,
    )
}

/** The same words as on iOS. */
private const val NOT_READ = "Goose could not read what your scores use."

private fun sourceOf(estimate: CoreMath.HrMax) = if (estimate.source == "measured") "Measured in workouts" else "Worked out from your age"

/** What the core answered: a number, 0 when it has nothing to work one out from, or null when it gave no answer. */
private class Estimate(val found: CoreMath.HrMax?)

/**
 * The user's own number and, while there is one, what Goose uses once it is given back. That can be tapped when the core has said what
 * it is, so nobody gives a number up for one they have not seen. [keep] takes 0 for "given back".
 */
@Composable
private fun HeartRateSheet(profile: ProfileStore, units: GooseBodyUnits, keep: (Int) -> Unit, close: () -> Unit) {
    val own = profile.hrMaxOverride.takeIf { it > 0 }
    var tries by remember { mutableIntStateOf(0) }
    // Null while the core works it out.
    val estimate by produceState<Estimate?>(null, tries) {
        value = null
        value = Estimate(withContext(Dispatchers.IO) { runCatchingCancellable { profile.estimatedHrMax() }.getOrNull() })
    }
    NumberSheet(
        GooseBodyNumber.HeartRate, units, own?.let { GooseBodyValue(GooseBodyNumber.HeartRate, it.toDouble()) },
        save = { keep(it.value.roundToInt()) }, close = close,
        other = if (own == null) null else GooseAction("Use Goose's estimate", enabled = estimate?.found != null) {
            keep(0)
            close()
        },
    ) {
        if (own != null) {
            val found = estimate?.found
            GooseListRow(
                title = "Goose's estimate",
                kind = when {
                    estimate == null -> GooseRowKind.Reading(GooseShown.Loading)
                    found == null -> GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded))
                    found.bpm > 0 -> GooseRowKind.Reading(GooseShown.Value(GooseFormatter.heartRate(found.bpm.toDouble())))
                    else -> GooseRowKind.NotYet("Needs your date of birth")
                },
                detail = found?.takeIf { it.bpm > 0 }?.let(::sourceOf),
                inSheet = true,
                problem = NOT_READ.takeIf { estimate != null && found == null },
                retry = GooseAction("Try again") { tries++ },
            )
        }
    }
}

/** The words on a number's sheet. What it may be, how it is read and what a refusal says belong to [GooseBodyNumber]. */
private class NumberWords(val title: String, val ask: String, val action: String, val fields: List<String>)

/** The same words as `ProfileNumberSheet.words` on iOS. [NumberWords.ask] is on the button while there is nothing to save. */
private fun GooseBodyNumber.words(units: GooseBodyUnits): NumberWords = when (this) {
    GooseBodyNumber.Weight -> NumberWords("Weight", "Enter your weight", "Save weight", listOf("Weight"))
    GooseBodyNumber.Height -> NumberWords(
        "Height", "Enter your height", "Save height", if (units == GooseBodyUnits.Metric) listOf("Height") else listOf("Feet", "Inches"),
    )
    GooseBodyNumber.HeartRate ->
        NumberWords("Highest heart rate", "Enter your highest heart rate", "Save heart rate", listOf("Highest heart rate"))
}

// One detail on a sheet. Nothing is kept before Save

/** What the three sheets share: closing one with a change on it asks first. [other] stands beside Save and acts at once. */
@Composable
private fun ProfileSheet(
    title: String,
    hasChange: Boolean,
    save: GooseAction,
    close: () -> Unit,
    other: GooseAction? = null,
    lines: List<String> = emptyList(),
    problem: String? = null,
    fields: @Composable () -> Unit,
) {
    var asks by rememberSaveable { mutableStateOf(false) }
    val question = GooseSheetQuestion(
        title = "Discard this change?",
        sentences = listOf("Your profile stays as it was."),
        buttons = listOf(
            GooseSheetButton(GooseAction("Discard change", run = close), GooseButtonKind.Destructive),
            GooseSheetButton(GooseAction("Keep editing") { asks = false }, GooseButtonKind.Main),
        ),
    )
    GooseSheet(
        title = title,
        dismiss = { if (hasChange) asks = true else close() },
        footer = {
            GooseSheetFooter(
                lines = lines,
                buttons = listOfNotNull(
                    other?.let { GooseSheetButton(it, GooseButtonKind.Secondary) },
                    GooseSheetButton(save, GooseButtonKind.Main),
                ),
                problem = problem,
            )
        },
        question = if (asks) question else null,
        content = fields,
    )
}

@Composable
private fun NameSheet(stored: String, save: (String) -> Unit, close: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(stored) }
    val typed = text.trim()
    // An empty name takes the stored one away.
    val canSave = typed.isNotEmpty() || stored.isNotEmpty()
    ProfileSheet(
        title = "Name",
        hasChange = typed != stored,
        save = GooseAction(if (canSave) "Save name" else "Enter a name", enabled = canSave) {
            save(typed)
            close()
        },
        close = close,
    ) {
        GooseField(label = "Name", text = text, change = { text = it }, opensKeyboard = true, id = "name")
    }
}

/** [under] stands below the field: where the stored number is from, or what [other] puts in its place. */
@Composable
private fun NumberSheet(
    number: GooseBodyNumber,
    units: GooseBodyUnits,
    stored: GooseBodyValue?,
    save: (GooseBodyValue) -> Unit,
    close: () -> Unit,
    other: GooseAction? = null,
    under: @Composable () -> Unit = {},
) {
    val words = number.words(units)
    val opened = remember(number, units, stored) { stored?.digits(units) ?: words.fields.map { "" } }
    var texts by rememberSaveable { mutableStateOf(ArrayList(opened)) }
    // Why Save was refused. It stands until the user types.
    var refusal by rememberSaveable { mutableStateOf<String?>(null) }
    val canSave = texts[0].isNotEmpty() && refusal == null

    fun finish() {
        if (texts == opened) return close()
        when (val entry = number.read(texts, units)) {
            is GooseBodyEntry.Refused -> refusal = entry.sentence
            is GooseBodyEntry.Typed -> {
                save(entry.body)
                close()
            }
        }
    }

    @Composable
    fun Field(index: Int) = GooseField(
        label = words.fields[index], text = texts[index],
        change = { typed ->
            texts = ArrayList(texts).also { it[index] = typed }
            refusal = null
        },
        unit = number.fields(units)[index], error = refusal?.takeIf { number.wrongField(texts, units) == index },
        kind = GooseFieldKind.Number, opensKeyboard = index == 0, id = "$number $index", submit = { finish() },
    )

    ProfileSheet(
        title = words.title,
        hasChange = texts != opened,
        save = GooseAction(if (canSave) words.action else words.ask, enabled = canSave) { finish() },
        close = close,
        other = other,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            if (words.fields.size > 1) GooseFieldPair(first = { Field(0) }, second = { Field(1) }) else Field(0)
            under()
        }
    }
}

/** Where the calendar opens while no date was entered. It is not a date before the user picks one. */
private const val PICKER_YEARS_BACK = 30L

private fun LocalDate.utcMillis(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

/** The phone's own calendar, which goes to a year in two taps. A day that has not come is off. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BirthSheet(stored: LocalDate?, today: LocalDate, save: (LocalDate) -> Unit, close: () -> Unit) {
    val state = rememberDatePickerState(
        initialSelectedDateMillis = stored?.utcMillis(),
        initialDisplayedMonthMillis = (stored ?: today.minusYears(PICKER_YEARS_BACK).withDayOfYear(1)).utcMillis(),
        // The picker refuses to open on a date outside its years, and an older build could keep one from 1900 on.
        yearRange = minOf(today.year - GooseAge.allowed.last - 1, stored?.year ?: today.year)..today.year,
        selectableDates = remember(today) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis <= today.utcMillis()
                override fun isSelectableYear(year: Int): Boolean = year <= today.year
            }
        },
    )
    val chosen = state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
    val allowed = chosen?.takeIf { GooseAge.years(it, today) in GooseAge.allowed }
    val ages = GooseFormatter.range(GooseAge.allowed.first.toDouble(), GooseAge.allowed.last.toDouble(), "years")
    ProfileSheet(
        title = "Date of birth",
        hasChange = chosen != stored,
        save = GooseAction(if (allowed == null) "Choose your date of birth" else "Save date of birth", enabled = allowed != null) {
            if (allowed != null && allowed != stored) save(allowed)
            close()
        },
        close = close,
        lines = listOfNotNull(allowed?.let { GooseFormatter.shortDate(it, today) }),
        problem = if (chosen != null && allowed == null) "Choose a date ${ages.text} ago" else null,
    ) {
        val tokens = GooseTheme.tokens
        // It wants 360, which is more than the sheet's margins leave on a small phone.
        edgeToEdge {
            DatePicker(
                state = state,
                modifier = Modifier.fillMaxWidth(),
                title = null,
                headline = null,
                showModeToggle = false,
                colors = DatePickerDefaults.colors(
                    containerColor = tokens.sheet,
                    weekdayContentColor = tokens.textTertiary,
                    subheadContentColor = tokens.textPrimary,
                    navigationContentColor = tokens.textPrimary,
                    yearContentColor = tokens.textPrimary,
                    currentYearContentColor = tokens.textPrimary,
                    selectedYearContentColor = tokens.textOnMain,
                    selectedYearContainerColor = tokens.textPrimary,
                    dayContentColor = tokens.textPrimary,
                    disabledDayContentColor = tokens.textTertiary,
                    selectedDayContentColor = tokens.textOnMain,
                    selectedDayContainerColor = tokens.textPrimary,
                    todayContentColor = tokens.textPrimary,
                    todayDateBorderColor = tokens.textTertiary,
                    dividerColor = tokens.line,
                ),
            )
        }
    }
}
