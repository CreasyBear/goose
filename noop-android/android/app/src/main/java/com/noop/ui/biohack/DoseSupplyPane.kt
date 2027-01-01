package com.noop.ui.biohack

import com.noop.readmodel.LoadState
import com.noop.readmodel.FailureReason

import com.noop.domain.GooseSessionClocks
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBiohack
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGooseWire
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.noop.data.GooseStoreGateway
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import android.content.Context
import com.noop.core.usualDose
import com.noop.data.InjectionSiteCode
import com.noop.data.SiteRotationStatusDto
import com.noop.data.VialBenchLotCardDto
import com.noop.ui.capture.CaptureLotSanitizer
import com.noop.ui.capture.exactAmountText
import com.noop.ui.capture.supplyNote
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseScale
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import com.noop.ui.designsystem.instruments.GooseRefusalSheetBody
import com.noop.ui.designsystem.instruments.GooseRefusalSheetFooter
import com.noop.ui.designsystem.instruments.RefusalSheetSpec
import com.noop.ui.journal.JournalFormat
import com.noop.ui.journal.JournalPage
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

private val SUPPLY_UNIT_PRESETS: List<String> = listOf("doses", "shots", "capsules", "mL")

/** What can be counted beside vials. The vials say how much is in them, so the core refuses any other count. */
private val PIECE_UNIT_PRESETS: List<String> = listOf("capsules", "tablets", "pens")

/** The units a vial is measured in: a supply in one of them, for a compound with vials, is what the vials hold. */
private val VIAL_UNITS: Set<String> = setOf("mg", "iu")

@Composable
internal fun DoseSupplyPane(
    allCompounds: List<PkCompoundSpec>,
    savedPresets: List<PkPreset>,
    inventoryByCompoundId: Map<String, PkInventoryItem>,
    initialCompoundId: String? = null,
    initialTab: PkReconstitutionSheetTab = PkReconstitutionSheetTab.VIAL_U100,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyPresetDose: ((compoundId: String, quantity: DoseQuantity, label: String, presetId: String?) -> Unit)? = null,
    onReconstituteVial: ((com.noop.core.CoreBiohack.ReconstituteVialArgs) -> Unit)? = null,
    onSaveInventory: (PkInventoryItem) -> Unit,
    onDeleteInventory: (String) -> Unit,
    initialBenchLots: List<VialBenchLotCardDto> = emptyList(),
    initialRefusedExpiredLot: VialBenchLotCardDto? = null,
    initialSiteStatus: SiteRotationStatusDto? = null,
    selectedSiteCode: String? = null,
    selectedLotId: String? = null,
    onSelectSite: ((siteCode: String, source: String) -> Unit)? = null,
    onSelectLot: ((lot: VialBenchLotCardDto, source: String) -> Unit)? = null,
    onLotsLoaded: ((List<VialBenchLotCardDto>) -> Unit)? = null,
    /** The vials the core says the dose being logged can come from. Null when there is no such dose. */
    usableLotIds: Set<String>? = null,
    nowEpochSecOverride: Long? = null,
    /** The core's answer for [initialBenchLots], when they are given in place of the read. */
    initialOpenLotIds: List<String> = emptyList(),
    initialLotInUseId: String? = null,
    showCompoundPicker: Boolean = true,
    showHeaderBadge: Boolean = true,
    /** Whether the form of a new vial holds something that is not saved. */
    onEdited: (Boolean) -> Unit = {},
) {
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    val initialCanonical = remember(initialCompoundId, allCompounds) { resolveCanonicalPkCompoundId(initialCompoundId, allCompounds) }
    var selectedSpec by remember(initialCanonical, allCompounds.size) {
        val match = initialCanonical?.let { id -> allCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) } }
            ?: allCompounds.firstOrNull { it.id == ClinicalCatalog.TIRZEPATIDE_SC.id }
            ?: allCompounds.first()
        mutableStateOf(match)
    }
    val compoundPresets = remember(savedPresets, selectedSpec.id) {
        savedPresets.filter { it.compoundId.equals(selectedSpec.id, ignoreCase = true) }
    }
    val currentInventory = inventoryByCompoundId[selectedSpec.id.lowercase(Locale.US)]

    val context = LocalContext.current
    val zone = GooseSessionClocks.current().zone
    val tokens = GooseTheme.tokens
    val seededLots = remember(selectedSpec.id, initialBenchLots) {
        initialBenchLots.filter { ClinicalCatalog.matchesSpec(selectedSpec, it.compoundId) }
    }
    var benchLots by remember(selectedSpec.id) { mutableStateOf(seededLots) }
    var refusedExpiredLot by remember(selectedSpec.id) { mutableStateOf<VialBenchLotCardDto?>(initialRefusedExpiredLot) }
    var previewRefusalModal by remember(selectedSpec.id) { mutableStateOf(false) }
    var activeLotId by remember(selectedSpec.id, selectedLotId) {
        mutableStateOf(selectedLotId?.takeIf { it.isNotBlank() } ?: initialLotInUseId)
    }
    // Which vials are open, and which is in use, is the core's (`biohack.vialLots`).
    var openLotIds by remember(selectedSpec.id) { mutableStateOf(initialOpenLotIds) }
    // What the count of a vial cannot follow, by the vial.
    var countNotes by remember(selectedSpec.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var siteStatus by remember(selectedSpec.id) { mutableStateOf<SiteRotationStatusDto?>(initialSiteStatus) }
    var selectedSite by remember(selectedSpec.id, selectedSiteCode) {
        mutableStateOf<InjectionSiteCode?>(
            selectedSiteCode?.let { code -> InjectionSiteCode.entries.firstOrNull { it.name == code } }
                ?: initialSiteStatus?.recommendedSite,
        )
    }
    var showSiteSheet by remember(selectedSpec.id) { mutableStateOf(false) }
    var benchStatus by remember(selectedSpec.id) { mutableStateOf<LoadState<Unit>>(
        if (seededLots.isNotEmpty() || com.noop.ui.today.GooseSampleSandbox.isSampleActive(context))
            LoadState.Loaded(Unit) else LoadState.Loading
    ) }
    var attempts by remember(selectedSpec.id) { mutableStateOf(0) }
    LaunchedEffect(selectedSpec.id, attempts) {
        if (benchStatus is LoadState.Loaded) return@LaunchedEffect
        benchStatus = LoadState.Loading
        val nowSec = nowEpochSecOverride ?: GooseSessionClocks.current().nowSec()
        val zoneRec = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))
        val snap = runCatchingCancellable {
            CoreBiohack.vialBench(
                dbPath = CoreBiohack.defaultDbPath(context.applicationContext),
                zone = zoneRec,
                nowEpochSec = nowSec,
                compoundId = selectedSpec.id,
            )
        }.getOrElse {
            benchStatus = LoadState.Unavailable(FailureReason.Storage)
            return@LaunchedEffect
        }
        val inUse = runCatchingCancellable {
            CoreBiohack.vialLots(
                CoreBiohack.VialLotsArgs(
                    dbPath = CoreBiohack.defaultDbPath(context.applicationContext),
                    compoundId = selectedSpec.id,
                    nowEpochSec = nowSec,
                    zone = zoneRec,
                ),
            )
        }.getOrElse {
            benchStatus = LoadState.Unavailable(FailureReason.Storage)
            return@LaunchedEffect
        }
        val lots = snap.lots
        benchLots = lots
        onLotsLoaded?.invoke(lots)
        benchStatus = LoadState.Loaded(Unit)
        openLotIds = inUse.openLotIds
        countNotes = inUse.supplies.mapNotNull { supply -> supply.note?.let { supply.lotId to it } }.toMap()
        activeLotId = selectedLotId?.takeIf { id -> lots.any { it.id == id } }
            ?: inUse.lotInUseId
        val rot = runCatchingCancellable {
            CoreBiohack.siteRotation(
                dbPath = CoreBiohack.defaultDbPath(context.applicationContext),
                zone = zoneRec,
                compoundId = selectedSpec.id,
                route = selectedSpec.defaultRoute,
                policy = null,
                allowedSites = SIX_ZONE_ROTATION_SITES,
                nowEpochSec = nowSec,
                cooldownDays = 7,
            )
        }.getOrNull()
        if (rot != null) {
            siteStatus = rot
            if (selectedSiteCode == null) {
                rot.recommendedSite?.let { selectedSite = it }
            }
        }
    }

    val activeLot = benchLots.firstOrNull { it.id == activeLotId }
    val expiredLot = benchLots.firstOrNull { it.isExpired }
    val siteLabel = selectedSite?.let(JournalPage::siteLabel) ?: "Not recorded"
    val siteDays = selectedSite?.let { siteStatus?.daysSinceBySite?.get(it.name) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        if (showCompoundPicker) {
            CaptureChoices(items = PkReconstitutionSheetTab.entries.map { it to it.label }, selected = activeTab, onSelect = { activeTab = it })
            CompoundCatalogSelector(
                allCompounds = allCompounds,
                selectedCompoundId = selectedSpec.id,
                recentCompoundIds = inventoryByCompoundId.keys + savedPresets.map { it.compoundId },
                onSelect = { selectedSpec = it },
            )
        }
        when (benchStatus) {
            LoadState.Loading -> {
                CoreText("Loading supply…", role = GooseType.Body)
                return@Column
            }
            is LoadState.Unavailable -> {
                CoreText("Supply could not be loaded.", role = GooseType.Body)
                CaptureSecondary(text = "Try again", onClick = { attempts++ }, modifier = Modifier.fillMaxWidth())
                return@Column
            }
            is LoadState.Loaded -> Unit
        }
        if (refusedExpiredLot != null) {
            val expired = refusedExpiredLot!!
            val balance = GooseFormatter.vialBalance(expired.remainingAmount, expired.unitLabel)
            val replacement = benchLots.firstOrNull { it.id != expired.id && usableLotIds?.contains(it.id) ?: !it.isExpired }
            val nowSec = remember(expired.id, nowEpochSecOverride) { nowEpochSecOverride ?: GooseSessionClocks.current().nowSec() }
            val remainingFrac = if (expired.initialAmount > 0.0) {
                (expired.remainingAmount / expired.initialAmount).toFloat().coerceIn(0f, 1f)
            } else 0f
            val thresholdFrac = if (expired.initialAmount > 0.0 && expired.lowThreshold > 0.0) {
                (expired.lowThreshold / expired.initialAmount).coerceIn(0.0, 1.0)
            } else 0.075
            val hoursPast = expired.expiresAtEpochSec?.let { exp ->
                ((nowSec - exp).coerceAtLeast(0L) / 3600.0)
            }
            val elapsedLabel = hoursPast?.let { "${JournalFormat.number(it, 1)} h past" } ?: "Expired"
            val expText = expired.expiresAtEpochSec?.let {
                "Expired ${JournalFormat.monthDay(JournalFormat.bioDay(it, zone))} ${JournalFormat.clock(it, zone)}"
            } ?: "Expired lot"
            val expiredDisplay = expired.label.ifBlank {
                CaptureLotSanitizer.humanLotName(expired.id, selectedSpec.name, isExpired = true)
            }
            val replacementDisplay = replacement?.let { r ->
                r.label.ifBlank { CaptureLotSanitizer.humanLotName(r.id, selectedSpec.name, isExpired = false) }
            } ?: "No active lot"

            // Header matching vial-bench-expired.png
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText("${formatPkChipLabel(selectedSpec)} Lot", role = GooseType.SectionHeading, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    CoreText("Expired · Inactive", role = GooseType.DiagnosticsMono, color = tokens.sigDanger)
                }
                GoosePill(
                    PillSpec(PillSpec.Kind.Chip, listOf(Action("exp_pill", "Expired", selected = true, enabled = false)), dot = Signal.Danger, singleLine = true),
                ) {}
            }
            // Crimson SAFETY REFUSAL card
            GooseSurface(tier = Tier.Instrument, wash = Wash.Hero(Signal.Danger), cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CoreText("SAFETY REFUSAL", role = GooseType.DiagnosticsMono, color = tokens.sigDanger)
                        CoreText(elapsedLabel, role = GooseType.DiagnosticsMono, color = tokens.sigDanger)
                    }
                    CoreText("This vial has expired", role = GooseType.CardTitle, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    CoreText(expiredDisplay, role = GooseType.DiagnosticsMono, color = tokens.contentSecondary)
                    CoreText(
                        "$expText. A dose cannot be drawn from it now. You can still log the dose, from another vial or from none.",
                        role = GooseType.Caption,
                        color = tokens.contentSecondary,
                    )
                    GooseSurface(tier = Tier.GraphCanvas, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            GooseText(balance, GooseType.CaptureReadout, digits = true)
                            CoreText("LOCKED · ${stockShare(expired)}", role = GooseType.DiagnosticsMono, color = tokens.sigDanger)
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Track,
                                    samples = listOf(remainingFrac.toDouble()),
                                    domain = 0.0..1.0,
                                    signal = Signal.Danger,
                                    spoken = "Expired lot locked balance, ${balance.spoken}",
                                    colorOverride = tokens.sigDanger,
                                ),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                CoreText("Still in the vial", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                                CoreText("Threshold ${JournalFormat.number(thresholdFrac * 100.0, 1)}%", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                            }
                        }
                    }
                }
            }
            // LOT COMPARISON card
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    CoreText("LOT COMPARISON", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            CoreText(expiredDisplay, role = GooseType.TabularSmall, color = tokens.sigDanger, weight = FontWeight.SemiBold)
                            CoreText("$expText · $elapsedLabel", role = GooseType.Caption, color = tokens.coreInkTertiary)
                        }
                        CoreText("Expired", role = GooseType.AxisTabular, color = tokens.sigDanger, weight = FontWeight.SemiBold)
                    }
                    replacement?.let { r ->
                        val rHoursLeft = r.expiresAtEpochSec?.let { ((it - nowSec).coerceAtLeast(0L) / 3600.0) }
                        val rExpLabel = r.expiresAtEpochSec?.let {
                            "${JournalFormat.monthDay(JournalFormat.bioDay(it, zone))} ${JournalFormat.clock(it, zone)}"
                        }
                        val rMeta = listOfNotNull(
                            "${GooseFormatter.vialBalance(r.remainingAmount, r.unitLabel).text} left",
                            r.remainingDoses?.let { "$it draws" },
                            rHoursLeft?.let { "${JournalFormat.number(it, 1)} h left" },
                            rExpLabel,
                        ).joinToString(" · ")
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                CoreText(replacementDisplay, role = GooseType.TabularSmall, color = tokens.sigMint, weight = FontWeight.SemiBold)
                                CoreText(rMeta, role = GooseType.Caption, color = tokens.coreInkTertiary)
                            }
                            CoreText("Ready", role = GooseType.AxisTabular, color = tokens.sigMint, weight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            // DRAW GUARD CONTRACT card
            GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    CoreText("DRAW GUARD CONTRACT", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CoreText("Target dose", role = GooseType.Caption, color = tokens.contentSecondary)
                        CoreText(
                            replacement?.u100UnitsPerDose?.let {
                                "${replacement.targetDose()?.formatLogged() ?: "Dose not set"} · ${GooseFormatter.vialMeasure(it, "U").text}"
                            } ?: "—",
                            role = GooseType.AxisTabular, color = tokens.contentPrimary,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CoreText("Recommended site", role = GooseType.Caption, color = tokens.contentSecondary)
                        CoreText(
                            if (siteDays != null) "$siteLabel (${siteDays}d)" else siteLabel,
                            role = GooseType.AxisTabular, color = tokens.sigMint,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CoreText("Audit trail", role = GooseType.Caption, color = tokens.contentSecondary)
                        CoreText("Retained read-only", role = GooseType.AxisTabular, color = tokens.contentPrimary)
                    }
                }
            }
            if (previewRefusalModal) {
                val refusalSpec = RefusalSheetSpec(
                    statusEyebrow = "EXPIRED · INACTIVE",
                    elapsedLabel = expText,
                    entityId = expiredDisplay,
                    detail = "A dose cannot be drawn from this vial now. You can still log the dose, from another vial or from none.",
                    remainingLabel = balance.text,
                    remainingFraction = remainingFrac,
                    flagsText = "Expired · Not drawn from",
                    replacementTitle = replacementDisplay,
                    replacementMeta = replacement?.let {
                        listOfNotNull(
                            GooseFormatter.vialBalance(it.remainingAmount, it.unitLabel).text,
                            it.remainingDoses?.let { count -> "$count draws left" },
                        ).joinToString(" · ")
                    } ?: "Reconstitute a fresh vial",
                    caliperSummary = replacement?.u100UnitsPerDose?.let {
                        "${GooseFormatter.vialMeasure(it, "U").text} · ${replacement.targetDose()?.formatLogged() ?: "Dose not set"}"
                    } ?: "—",
                    cancelLabel = "Cancel",
                    primaryActionLabel = if (replacement != null) "Switch to active lot" else "Dismiss",
                    primaryActionId = "switch_active_lot",
                )
                GooseRefusalSheetBody(refusalSpec)
                GooseRefusalSheetFooter(refusalSpec) { ev ->
                    if (ev.command is Event.Command.Activate && replacement != null) {
                        activeLotId = replacement.id
                        onSelectLot?.invoke(replacement, "userPicked")
                        refusedExpiredLot = null
                    }
                    previewRefusalModal = false
                }
            }
            // Dual bottom CTAs
            GoosePill(
                PillSpec(PillSpec.Kind.Primary, listOf(Action("switch_active_cta", if (replacement != null) "Switch to active lot" else "Dismiss")), singleLine = true),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (replacement != null) {
                    activeLotId = replacement.id
                    onSelectLot?.invoke(replacement, "userPicked")
                }
                refusedExpiredLot = null
                previewRefusalModal = false
            }
            GoosePill(
                PillSpec(PillSpec.Kind.Destructive, listOf(Action("preview_refusal_cta", "Log from expired lot · Preview refusal")), singleLine = true),
                modifier = Modifier.fillMaxWidth(),
            ) { previewRefusalModal = !previewRefusalModal }
        } else {
            val open = openLotIds.mapNotNull { id -> benchLots.firstOrNull { it.id == id } }
            if (activeTab == PkReconstitutionSheetTab.VIAL_U100 && open.size > 1) {
                Column(Modifier.fillMaxWidth()) {
                    CoreText("${open.size} open vials", role = GooseType.TabularSmall, color = tokens.contentSecondary)
                    open.forEach { lot ->
                        val left = "${GooseFormatter.vialBalance(lot.remainingAmount, lot.unitLabel).text} left"
                        GooseCoreNavRow(
                            title = lot.label.ifBlank { CaptureLotSanitizer.humanLotName(lot.id, selectedSpec.name, isExpired = false) },
                            subtitle = if (lot.id == activeLotId) "$left · Shown" else left,
                            onClick = { activeLotId = lot.id },
                        )
                    }
                }
            }
            when (activeTab) {
                PkReconstitutionSheetTab.VIAL_U100 -> InlineVialCalculator(
                    spec = selectedSpec,
                    savedPresets = compoundPresets.filter { it.mode == PkPresetMode.VIAL_RECONSTITUTION },
                    activeLot = activeLot,
                    countNote = supplyNote(activeLot?.let { countNotes[it.id] }),
                    isLotSelectedForDraft = activeLot != null && activeLot.id == selectedLotId,
                    onSelectActiveLot = if (onSelectLot != null) { lot -> onSelectLot(lot, "userPicked") } else null,
                    expiredLot = expiredLot,
                    siteLabel = siteLabel,
                    siteDays = siteDays,
                    selectedSiteCode = selectedSiteCode,
                    onOpenSiteRotation = { showSiteSheet = true },
                    onOpenExpiredLot = { lot -> refusedExpiredLot = lot; previewRefusalModal = false },
                    onSavePreset = onSavePreset,
                    onDeletePreset = onDeletePreset,
                    onApplyDose = onApplyPresetDose,
                    onReconstituteVial = onReconstituteVial,
                    nowEpochSecOverride = nowEpochSecOverride,
                    showHeaderBadge = showHeaderBadge,
                    onEdited = onEdited,
                )
                PkReconstitutionSheetTab.CAPSULE_PEN -> InlineUnitPresetBuilder(
                    spec = selectedSpec,
                    savedPresets = compoundPresets.filter { it.mode != PkPresetMode.VIAL_RECONSTITUTION },
                    onSavePreset = onSavePreset,
                    onDeletePreset = onDeletePreset,
                    onApplyDose = onApplyPresetDose,
                )
                PkReconstitutionSheetTab.SUPPLY -> InlineSupplyEditor(
                    spec = selectedSpec,
                    currentInventory = currentInventory,
                    hasVials = benchLots.isNotEmpty(),
                    onSaveInventory = onSaveInventory,
                    onDeleteInventory = onDeleteInventory,
                )
            }
        }
    }

    if (showSiteSheet) {
        SiteRotationOverlay(
            status = siteStatus,
            initialSelectedSite = selectedSite,
            onSelectSite = { picked ->
                selectedSite = picked
                val src = if (picked == siteStatus?.recommendedSite) "acceptedSuggestion" else "userPicked"
                onSelectSite?.invoke(picked.name, src)
                showSiteSheet = false
            },
            onDismiss = { showSiteSheet = false },
        )
    }
}

/** The dose saved with this vial. Null when the amount or its unit is missing: a missing unit is not mg. */
internal fun VialBenchLotCardDto.targetDose(): DoseQuantity? {
    val unit = targetDoseUnit ?: return null
    return targetDoseAmount?.takeIf { it > 0.0 }?.let { DoseQuantity(it, DoseUnit.valueOf(unit.name)) }
}

/** The dose a vial is made up for, in the unit it was saved in: a 250 µg preset is not 250 mg. */
internal fun vialDoseEntry(dose: DoseQuantity) = CoreDoseRules.DoseEntry(exactAmountText(dose.amount), dose.unit)

private fun stockShare(lot: VialBenchLotCardDto): String {
    if (lot.initialAmount <= 0.0) return GooseFormatter.noValue
    val percent = lot.remainingAmount / lot.initialAmount * 100
    return when {
        lot.remainingAmount > 0 && percent < 1 -> "under 1%"
        percent == percent.roundToLong().toDouble() -> "${percent.roundToLong()}%"
        else -> "about ${percent.roundToLong()}%"
    }
}

@Composable
internal fun InlineVialCalculator(
    spec: PkCompoundSpec,
    savedPresets: List<PkPreset>,
    activeLot: VialBenchLotCardDto? = null,
    countNote: String? = null,
    isLotSelectedForDraft: Boolean = false,
    onSelectActiveLot: ((VialBenchLotCardDto) -> Unit)? = null,
    expiredLot: VialBenchLotCardDto? = null,
    siteLabel: String = "Left quad",
    siteDays: Int? = null,
    selectedSiteCode: String? = null,
    onOpenSiteRotation: () -> Unit = {},
    onOpenExpiredLot: (VialBenchLotCardDto) -> Unit = {},
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyDose: ((compoundId: String, quantity: DoseQuantity, label: String, presetId: String?) -> Unit)?,
    onReconstituteVial: ((com.noop.core.CoreBiohack.ReconstituteVialArgs) -> Unit)? = null,
    nowEpochSecOverride: Long? = null,
    showHeaderBadge: Boolean = true,
    onEdited: (Boolean) -> Unit = {},
) {
    val tokens = GooseTheme.tokens
    val zone = GooseSessionClocks.current().zone
    // What the vial holds, in one of the units of its compound. A vial of a compound that weighs something starts in mg.
    var vialAmount by remember(spec.id, activeLot?.id) {
        val unit = if (spec.defaultDose.unit.family == UnitFamily.MASS) DoseUnit.MG else spec.defaultDose.unit
        mutableStateOf(CoreDoseRules.DoseEntry(activeLot?.vialMg?.let(::exactAmountText).orEmpty(), unit))
    }
    var diluentMlText by remember(spec.id, activeLot?.id) {
        mutableStateOf(activeLot?.diluentMl?.let(::exactAmountText).orEmpty())
    }
    // Micro-dose safe: no 0.5 mg floor so 0.25 mg / 5 U BPC-157 stays exact.
    var targetDose by remember(spec.id, activeLot?.id) {
        // A saved vial shows the dose saved with it, or none. The usual dose is only a start for a new vial.
        val initial = if (activeLot != null) activeLot.targetDose() else spec.usualDose
        mutableStateOf(initial?.let(::vialDoseEntry) ?: CoreDoseRules.DoseEntry("", spec.defaultDose.unit))
    }
    var labelText by remember(spec.id) { mutableStateOf("") }
    var shelfDaysText by remember(spec.id) { mutableStateOf("") }
    // When it was mixed. Null is now, at the tap. Its last day is counted from this, and a dose from before it was mixed cannot have
    // come from it, so a vial that is typed in days later needs its own time.
    var mixedAt by remember(spec.id) { mutableStateOf<Long?>(null) }
    var setsMixed by remember(spec.id) { mutableStateOf(false) }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }
    // As the form opened. What differs from it was typed or chosen here. A unit alone is nothing yet.
    val typed = listOf(vialAmount.amountText, diluentMlText, targetDose.amountText, labelText, shelfDaysText, mixedAt?.toString().orEmpty())
    val opened = remember(spec.id, activeLot?.id) { typed }
    LaunchedEffect(typed != opened) { onEdited(typed != opened) }
    DisposableEffect(Unit) { onDispose { onEdited(false) } }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picked by remember(spec.id) { mutableStateOf<String?>(null) }
    var vialUnits by remember(spec.id) { mutableStateOf(listOf(vialAmount.unit)) }
    LaunchedEffect(spec.id) {
        val answer = runCatchingCancellable {
            withContext(Dispatchers.IO) { GooseStoreGateway.biohackStoreBlocking(context, "the vial units")?.offeredUnits(spec.id) }
        }.getOrNull()
        answer?.let { vialUnits = it.units }
    }

    // The preview is arithmetic in mg. A vial in IU has no mg, so it has none.
    val result = remember(vialAmount, diluentMlText, targetDose) {
        PkReconstitutionMath.computeVialReconstitutionOrNull(
            vialTotalMg = vialAmount.mg,
            diluentMl = diluentMlText.trim().toDoubleOrNull(),
            targetDoseMg = targetDose.mg,
        )
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        // Header matching vial-bench-low.png (humanized lot label — no raw ID leak)
        if (activeLot != null) {
            val humanLot = activeLot.label.ifBlank {
                CaptureLotSanitizer.humanLotName(activeLot.id, spec.name, isExpired = false)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    CoreText("${formatPkChipLabel(spec)} Vial", role = GooseType.SectionHeading, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                    CoreText("$humanLot · Active", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                }
                if (activeLot.isLow && showHeaderBadge) {
                    GoosePill(
                        PillSpec(
                            PillSpec.Kind.Chip,
                            listOf(Action("low_stock_chip", activeLot.remainingDoses?.let { "Low stock · $it left" } ?: "Low stock", selected = true, enabled = false)),
                            dot = Signal.Caffeine,
                            singleLine = true,
                        ),
                    ) {}
                }
            }
        }
        // Keep the full draw in the headline and speech. The ruler has one line between its two buttons.
        if (result != null) {
            val unitsNow = result.u100SyringeUnits.coerceAtLeast(0.0)
            // As the button and the vial's own name say it: 22.5 units is not 23.
            val drawn = result.formatU100Units()
            val maxTicks = maxOf(400L, kotlin.math.ceil(unitsNow * 4.0 * 1.25).toLong())
            val tickVal = (unitsNow * 4.0).roundToLong().coerceAtLeast(0L)
            GooseSurface(tier = Tier.Instrument, wash = Wash.Hero(Signal.Oxygen), cornerMark = false, modifier = Modifier.fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().padding(GooseSpacing.S16),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CoreText("U-100 DRAW CALIPER", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                        CoreText(spec.defaultRoute.label, role = GooseType.DiagnosticsMono, color = tokens.sigOxygen)
                    }
                    GooseText(drawn, role = GooseType.CaptureReadout, color = tokens.contentPrimary, digits = true)
                    CoreText(
                        "${result.formatDrawMl()} · ${GooseFormatter.amount(result.targetDoseMg, DoseUnit.MG).text} · U-100",
                        role = GooseType.AxisTabular,
                        color = tokens.contentSecondary,
                    )
                    GooseScale(
                        model = ScaleSpec(
                            mode = ScaleSpec.Mode.PillRuler,
                            axis = ScaleSpec.Axis.Horizontal,
                            min = 0L,
                            max = maxTicks,
                            value = tickVal,
                            step = 4L,
                            unit = "U",
                            id = "vial_u100_caliper_${spec.id}",
                            label = "U-100 draw caliper",
                            quantum = 0.25,
                            display = GooseFormatter.u100Mark(unitsNow),
                            spoken = "$drawn on U-100, ${result.formatDrawMl()}",
                        ),
                    ) { ev ->
                        val adj = (ev.command as? Event.Command.Adjust)?.quantum ?: return@GooseScale
                        val nextUnits = adj * 0.25
                        val conc = result.concentrationMgPerMl
                        if (conc > 0.0) {
                            val nextDoseMg = (nextUnits / 100.0) * conc
                            targetDose = vialDoseEntry(DoseQuantity(nextDoseMg.coerceAtLeast(0.01), DoseUnit.MG).convertTo(targetDose.unit))
                            errorText = null
                        }
                    }
                    Column(Modifier.fillMaxWidth()) {
                        CoreText(
                            "${GooseFormatter.amount(result.vialTotalMg, DoseUnit.MG).text} / " +
                                "${GooseFormatter.amount(result.diluentMl, DoseUnit.ML).text} = ${result.formatConcentration()}",
                            role = GooseType.DiagnosticsMono,
                            color = tokens.coreInkTertiary,
                        )
                        CoreText("Target ${GooseFormatter.amount(result.targetDoseMg, DoseUnit.MG).text}", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                    }
                }
            }
        }
        // Warm amber-washed Vial Balance card
        if (activeLot != null && activeLot.initialAmount > 0.0) {
            val balance = GooseFormatter.vialBalance(activeLot.remainingAmount, activeLot.unitLabel)
            val nowSec = remember(activeLot.id, nowEpochSecOverride) { nowEpochSecOverride ?: GooseSessionClocks.current().nowSec() }
            val pctLong = ((activeLot.remainingAmount / activeLot.initialAmount) * 100.0).roundToLong().coerceIn(0L, 100L)
            val hoursLeft = activeLot.expiresAtEpochSec?.let { ((it - nowSec).coerceAtLeast(0L) / 3600.0) }
            val expLabel = activeLot.expiresAtEpochSec?.let {
                "Expires ${JournalFormat.monthDay(JournalFormat.bioDay(it, zone))} ${JournalFormat.clock(it, zone)}"
            } ?: "No expiry set"
            GooseSurface(
                tier = Tier.Slab,
                wash = if (activeLot.isLow) Wash.Active(Signal.Caffeine) else Wash.None,
                cornerMark = false,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.S16), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                            CoreText("REMAINING INVENTORY", role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                            CoreText("Vial Balance", role = GooseType.SectionHeading, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                        }
                        if (activeLot.isLow) {
                            CoreText(
                                "LOW · ≤ ${GooseFormatter.vialBalance(activeLot.lowThreshold, activeLot.unitLabel).text}",
                                role = GooseType.DiagnosticsMono,
                                color = tokens.sigCaffeine,
                            )
                        }
                    }
                    GooseText(balance, GooseType.CaptureReadout, digits = true)
                    CoreText(
                        listOfNotNull(stockShare(activeLot), activeLot.remainingDoses?.let { "$it draws" }).joinToString(" · "),
                        role = GooseType.AxisTabular,
                        color = tokens.contentSecondary,
                    )
                    countNote?.let { CoreText(it, role = GooseType.Caption, color = tokens.contentSecondary) }
                    GooseScale(
                        model = ScaleSpec(
                            mode = ScaleSpec.Mode.VernierBar,
                            axis = ScaleSpec.Axis.Horizontal,
                            min = 0L,
                            max = 100L,
                            value = pctLong,
                            step = 1L,
                            unit = "%",
                            enabled = false,
                            showsFocal = false,
                            id = "vial_remaining_vernier_${activeLot.id}",
                            label = "Remaining vial stock",
                            display = balance.text,
                            spoken = "${balance.spoken} remaining",
                        ),
                    ) {}
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        CoreText(hoursLeft?.let { "${JournalFormat.number(it, 1)} h left" } ?: "—", role = GooseType.DiagnosticsMono, color = tokens.sigCaffeine)
                        CoreText(expLabel, role = GooseType.DiagnosticsMono, color = tokens.coreInkTertiary)
                    }
                    if (onSelectActiveLot != null) {
                        GoosePill(
                            PillSpec(
                                if (isLotSelectedForDraft) PillSpec.Kind.Chip else PillSpec.Kind.Primary,
                                listOf(Action("use_active_lot_${activeLot.id}", if (isLotSelectedForDraft) "Using this vial" else "Use this vial")),
                                singleLine = true,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) { onSelectActiveLot(activeLot) }
                    }
                }
            }
        }
        // Cross-links card: Site rotation + Expired lot
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(GooseSpacing.S12), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenSiteRotation() },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        CoreText("Site rotation", role = GooseType.TabularSmall, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                        CoreText("6-zone ring · 7d cooldown ready", role = GooseType.Caption, color = tokens.coreInkTertiary)
                    }
                    CoreText(
                        if (selectedSiteCode != null) {
                            if (siteDays != null) "$siteLabel (${siteDays}d) ›" else "$siteLabel ›"
                        } else {
                            "Suggested: $siteLabel ›"
                        },
                        role = GooseType.AxisTabular,
                        color = tokens.sigMint,
                    )
                }
                if (expiredLot != null) {
                    val nowSecExp = remember(expiredLot.id, nowEpochSecOverride) { nowEpochSecOverride ?: GooseSessionClocks.current().nowSec() }
                    val expiredDisplay = expiredLot.label.ifBlank {
                        CaptureLotSanitizer.humanLotName(expiredLot.id, spec.name, isExpired = true)
                    }
                    val hoursPast = expiredLot.expiresAtEpochSec?.let { ((nowSecExp - it).coerceAtLeast(0L) / 3600.0) }
                    val expSubtitle = listOfNotNull(
                        expiredLot.id.takeIf(String::isNotBlank),
                        hoursPast?.let { "${JournalFormat.number(it, 1)} h past" },
                    ).joinToString(" · ").ifBlank { "Expired · Read-only audit trail" }
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenExpiredLot(expiredLot) },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            CoreText(expiredDisplay, role = GooseType.TabularSmall, color = tokens.contentPrimary, weight = FontWeight.SemiBold)
                            CoreText(expSubtitle, role = GooseType.Caption, color = tokens.coreInkTertiary)
                        }
                        CoreText("Expired ›", role = GooseType.AxisTabular, color = tokens.sigDanger)
                    }
                }
            }
        }
        // Primary confirm draw CTA (names only a confirmed site, never an unconfirmed suggestion)
        if (result != null) {
            val confirmedSite = selectedSiteCode?.let { c -> InjectionSiteCode.entries.firstOrNull { it.name == c } }?.let(JournalPage::siteLabel)
            val ctaLabel = listOfNotNull("Use ${result.formatU100Units()}", confirmedSite).joinToString(" · ")
            GoosePill(
                PillSpec(
                    PillSpec.Kind.Primary,
                    listOf(Action("confirm_draw_cta", ctaLabel)),
                    singleLine = true,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                onApplyDose?.invoke(spec.id, targetDose.quantity ?: DoseQuantity(result.targetDoseMg, DoseUnit.MG), ctaLabel, null)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            CaptureFormInput(vialAmount.amountText, { vialAmount = vialAmount.copy(amountText = it); errorText = null }, label = "Vial", suffix = vialAmount.unit.symbol, showClear = false, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            CaptureFormInput(diluentMlText, { diluentMlText = it; errorText = null }, label = "Diluent", suffix = "mL", showClear = false, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            CaptureFormInput(targetDose.amountText, { targetDose = targetDose.copy(amountText = it); errorText = null }, label = "Dose", suffix = targetDose.unit.symbol, showClear = false, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1.28f))
        }
        if (vialUnits.size > 1) {
            CaptureChoices(
                items = vialUnits.map { it to it.symbol },
                selected = vialAmount.unit,
                onSelect = { unit -> scope.launch { vialAmount = CoreDoseRules.changeUnit(vialAmount, unit) }; errorText = null },
            )
        }
        if (activeLot != null && activeLot.targetDose() == null && targetDose.amountText.isBlank()) {
            CoreText("No dose is set for this vial. Enter one to see its draw.", size = 12, color = tokens.contentSecondary)
        }
        CoreText(PkReconstitutionMath.ARITHMETIC_DISCLAIMER, size = 12, color = tokens.coreMeta)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            CaptureFormInput(labelText, { labelText = it }, label = "Vial label (optional)", modifier = Modifier.weight(1.4f))
            CaptureFormInput(shelfDaysText, { shelfDaysText = it; errorText = null }, label = "Use within", suffix = "days", showClear = false, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
        }
        if (onReconstituteVial != null) {
            val today = com.noop.biohack.logicalDayNow(zone)
            GooseListRow(
                title = "Mixed", kind = GooseRowKind.Link(mixedAt?.let { GooseFormatter.dateTime(it, zone, today) } ?: "Now"), inSheet = true,
                open = { setsMixed = !setsMixed },
            )
            if (setsMixed) {
                GooseTimePicker(
                    choice = mixedAt?.let(GooseTimeChoice::At) ?: GooseTimeChoice.Now, day = today, today = today, zone = zone,
                    now = GooseSessionClocks.current().nowSec(),
                    listedUnder = { com.noop.biohack.logicalDay(Instant.ofEpochSecond(it).atZone(zone)) },
                    change = { if (it !is GooseTimeChoice.Unset) mixedAt = (it as? GooseTimeChoice.At)?.moment },
                )
            }
        }
        if (savedPresets.isNotEmpty()) {
            SavedPresetList(
                presets = savedPresets,
                onSelect = { p ->
                    p.vialMg?.let { vialAmount = CoreDoseRules.DoseEntry(exactAmountText(it), DoseUnit.MG) }
                    p.diluentMl?.let { diluentMlText = exactAmountText(it) }
                    labelText = p.label
                    errorText = null
                    picked = p.id
                    scope.launch {
                        val answer = presetDoseOf(context, p.id)
                        if (picked != p.id) return@launch
                        val dose = answer.getOrNull()
                        if (dose == null) {
                            // The amount of the preset picked before is not this one's.
                            targetDose = CoreDoseRules.DoseEntry("", spec.defaultDose.unit)
                            errorText = presetWithoutDose(answer)
                        } else {
                            targetDose = vialDoseEntry(dose)
                            onApplyDose?.invoke(spec.id, dose, p.label, null)
                        }
                    }
                },
                onDelete = onDeletePreset,
            )
        }
        errorText?.let { CoreText(it, size = 12, color = tokens.signalWarning) }
        CaptureSecondary(
            text = if (result != null) "Reconstitute vial (${result.formatU100Units()})" else "Reconstitute vial",
            onClick = {
                val dose = targetDose.quantity
                val held = vialAmount.quantity
                val water = diluentMlText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                // A preset keeps mg, so without the core's op only a vial in mg can be kept.
                if (dose == null || held == null || water == null || (onReconstituteVial == null && result == null)) {
                    errorText = "Enter positive finite numbers for the vial's amount, diluent mL, and target dose."
                    return@CaptureSecondary
                }
                val computedLabel = labelText.trim().ifBlank {
                    listOfNotNull("${formatPkChipLabel(spec)} ${dose.formatLogged()}", result?.formatU100Units()).joinToString(" · ")
                }
                if (onReconstituteVial != null) {
                    val days = shelfDaysText.trim().toIntOrNull()?.takeIf { it > 0 }
                        ?: run { errorText = "Enter how many days this vial is good for."; return@CaptureSecondary }
                    val args = com.noop.core.CoreBiohack.ReconstituteVialArgs(
                        compoundId = spec.id,
                        label = computedLabel,
                        vialAmount = held.amount,
                        vialUnit = held.unit,
                        diluentMl = water,
                        targetDoseAmount = dose.amount,
                        targetDoseUnit = dose.unit,
                        shelfLifeDays = days,
                        route = spec.defaultRoute,
                        formulation = spec.defaultFormulation,
                        reconstitutedAtEpochSec = mixedAt ?: GooseSessionClocks.current().nowSec(),
                        deactivatePreviousLots = false,
                    )
                    onReconstituteVial(args)
                    return@CaptureSecondary
                } else {
                    checkNotNull(result)
                    onSavePreset(
                        PkPreset(
                            id = "preset_${UUID.randomUUID().toString().take(8)}", compoundId = spec.id, label = computedLabel,
                            mode = PkPresetMode.VIAL_RECONSTITUTION, vialMg = result.vialTotalMg, diluentMl = result.diluentMl,
                            defaultCountOrDose = dose.amount, unit = dose.unit, createdAtEpochSec = GooseSessionClocks.current().nowSec(),
                        ),
                    )
                }
                onApplyDose?.invoke(spec.id, dose, computedLabel, null)
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun InlineUnitPresetBuilder(
    spec: PkCompoundSpec,
    savedPresets: List<PkPreset>,
    onSavePreset: (PkPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onApplyDose: ((compoundId: String, quantity: DoseQuantity, label: String, presetId: String?) -> Unit)?,
) {
    val colors = GooseTheme.colors
    var mode by remember(spec.id) { mutableStateOf(PkPresetMode.CAPSULE_TABLET) }
    var strengthMgText by remember(spec.id) { mutableStateOf(spec.usualDose?.takeIf { it.family == UnitFamily.MASS }?.let { exactAmountText(it.toCanonical()) }.orEmpty()) }
    var countText by remember(spec.id) { mutableStateOf("1") }
    var displayUnit by remember(spec.id) {
        mutableStateOf(if (spec.defaultDose.unit.family == UnitFamily.MASS) spec.defaultDose.unit else DoseUnit.MG)
    }
    var labelText by remember(spec.id) { mutableStateOf("") }
    var shelfDaysText by remember(spec.id) { mutableStateOf("") }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var picked by remember(spec.id) { mutableStateOf<String?>(null) }
    // The units of this compound, from the core. It has no answer for a compound of the library it does not know, which then
    // keeps the one unit it is listed with.
    val context = LocalContext.current
    var offered by remember(spec.id) { mutableStateOf(listOf(spec.defaultDose.unit)) }
    LaunchedEffect(spec.id) {
        val answer = runCatchingCancellable {
            withContext(Dispatchers.IO) { GooseStoreGateway.biohackStoreBlocking(context, "the vial units")?.offeredUnits(spec.id) }
        }.getOrNull()
        answer?.let { offered = it.units }
    }
    // A preset here counts milligrams, so a compound that is not measured by mass cannot have one.
    val massUnits = offered.filter { it.family == UnitFamily.MASS }
    val shownUnit = displayUnit.takeIf { it in massUnits } ?: massUnits.firstOrNull() ?: DoseUnit.MG

    val conv = remember(strengthMgText, countText) {
        PkReconstitutionMath.computeUnitPresetTotalOrNull(strengthMgText.trim().toDoubleOrNull(), countText.trim().toDoubleOrNull())
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        CaptureChoices(items = listOf(PkPresetMode.CAPSULE_TABLET, PkPresetMode.CLICK_PEN).map { it to it.label }, selected = mode, onSelect = { mode = it })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            CaptureFormInput(strengthMgText, { strengthMgText = it; errorText = null }, label = if (mode == PkPresetMode.CLICK_PEN) "Per click" else "Per unit", suffix = "mg", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            CaptureFormInput(countText, { countText = it; errorText = null }, label = if (mode == PkPresetMode.CLICK_PEN) "Clicks" else "Count", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        }
        if (massUnits.isEmpty()) {
            val measured = offered.joinToString(" or ") { it.symbol }
            CoreText("${formatPkChipLabel(spec)} is measured in $measured. A preset here counts milligrams, so it cannot have one.", size = 12, color = colors.signalWarning)
        } else {
            CaptureChoices(items = massUnits.map { it to it.symbol }, selected = shownUnit, onSelect = { displayUnit = it })
        }
        GooseCoreNavRow(title = "Total", valueText = conv?.formatCompact(shownUnit) ?: "— ${shownUnit.symbol}")
        CoreText(PkReconstitutionMath.ARITHMETIC_DISCLAIMER, size = 12, color = colors.coreMeta)
        CaptureFormInput(labelText, { labelText = it }, label = "Preset label (optional)")
        if (savedPresets.isNotEmpty()) {
            SavedPresetList(
                presets = savedPresets,
                onSelect = { p ->
                    strengthMgText = p.unitStrengthMg?.let(::exactAmountText).orEmpty()
                    countText = exactAmountText(p.defaultCountOrDose)
                    labelText = p.label
                    errorText = null
                    picked = p.id
                    scope.launch {
                        val answer = presetDoseOf(context, p.id)
                        if (picked != p.id) return@launch
                        val dose = answer.getOrNull()
                        if (dose != null) onApplyDose?.invoke(spec.id, dose, p.label, p.id) else errorText = presetWithoutDose(answer)
                    }
                },
                onDelete = onDeletePreset,
            )
        }
        errorText?.let { CoreText(it, size = 12, color = colors.signalWarning) }
        CapturePrimary(
            text = if (conv != null) "Save preset (${conv.formatCompact(shownUnit)})" else "Save unit preset",
            enabled = massUnits.isNotEmpty(),
            onClick = {
                if (conv == null) {
                    errorText = "Enter positive finite numbers for unit strength and count."
                    return@CapturePrimary
                }
                val unitWord = if (mode == PkPresetMode.CLICK_PEN) "clicks" else "×"
                val computedLabel = labelText.trim().ifBlank { "${formatPkChipLabel(spec)} ${exactAmountText(conv.unitStrengthMg)}mg $unitWord ${exactAmountText(conv.count)}" }
                val presetId = "preset_${UUID.randomUUID().toString().take(8)}"
                onSavePreset(
                    PkPreset(
                        id = presetId, compoundId = spec.id, label = computedLabel,
                        mode = mode, unitStrengthMg = conv.unitStrengthMg, defaultCountOrDose = conv.count,
                        unit = shownUnit, createdAtEpochSec = GooseSessionClocks.current().nowSec(),
                    ),
                )
                onApplyDose?.invoke(spec.id, conv.toCanonicalQuantity(shownUnit), computedLabel, presetId)
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** What one use of the preset [id] is, as the core reads it. Null inside a success when the preset does not say. */
private suspend fun presetDoseOf(context: Context, id: String): Result<DoseQuantity?> = runCatchingCancellable {
    withContext(Dispatchers.IO) { GooseStoreGateway.biohackStoreBlocking(context, "a preset")?.presetDose(id) }
}

private fun presetWithoutDose(answer: Result<DoseQuantity?>): String =
    if (answer.isFailure) "Could not read this preset. Enter the dose." else "This preset does not say how much one holds. Enter it."

@Composable
private fun SavedPresetList(
    presets: List<PkPreset>,
    onSelect: (PkPreset) -> Unit,
    onDelete: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        CoreText("SAVED PRESETS", size = 12, color = GooseTheme.colors.coreMeta)
        presets.forEach { preset ->
            key(preset.id) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    GooseCoreNavRow(
                        title = preset.label,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(preset) },
                    )
                    // It goes at once. The notice over the form has the Undo.
                    CaptureDoor("Delete", onClick = { onDelete(preset.id) })
                }
            }
        }
    }
}

@Composable
private fun InlineSupplyEditor(
    spec: PkCompoundSpec,
    currentInventory: PkInventoryItem?,
    hasVials: Boolean,
    onSaveInventory: (PkInventoryItem) -> Unit,
    onDeleteInventory: (String) -> Unit,
) {
    val colors = GooseTheme.colors
    // The core answers with what the vials hold when nothing is counted by hand beside them.
    val vialsHold = currentInventory?.takeIf { hasVials && it.unitLabel.lowercase(Locale.US) in VIAL_UNITS }
    val counter = currentInventory?.takeIf { vialsHold == null }
    val units = if (hasVials) PIECE_UNIT_PRESETS else SUPPLY_UNIT_PRESETS.filter { label ->
        DoseUnit.fromCode(label)?.let { it.family == spec.unitFamily } ?: true
    }
    var unitLabel by remember(spec.id, counter?.unitLabel, hasVials) { mutableStateOf(counter?.unitLabel ?: units.first()) }
    var remainingText by remember(spec.id, counter?.remainingAmount) { mutableStateOf(counter?.remainingAmount?.let(::exactAmountText).orEmpty()) }
    var thresholdText by remember(spec.id, counter?.lowThreshold) { mutableStateOf(counter?.lowThreshold?.let(::exactAmountText).orEmpty()) }
    var errorText by remember(spec.id) { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        vialsHold?.let {
            CoreText("Vials hold ${GooseFormatter.vialBalance(it.remainingAmount, it.unitLabel).text}", size = 14, color = colors.contentPrimary)
        }
        CoreText("UNIT", size = 12, color = colors.coreMeta)
        CaptureChoices(items = units.map { it to it }, selected = unitLabel, onSelect = { picked ->
            // A count is not another unit's number: 4 doses are not 4 mL. Only the saved unit has the saved numbers.
            if (picked != unitLabel) {
                val saved = counter?.takeIf { it.unitLabel == picked }
                unitLabel = picked
                remainingText = saved?.remainingAmount?.let(::exactAmountText).orEmpty()
                thresholdText = saved?.lowThreshold?.let(::exactAmountText).orEmpty()
                errorText = null
            }
        })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            CaptureFormInput(remainingText, { remainingText = it; errorText = null }, label = "Remaining", suffix = unitLabel, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            CaptureFormInput(thresholdText, { thresholdText = it; errorText = null }, label = "Low alert", suffix = unitLabel, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf(4, 8, 30).forEach { addAmt ->
                CaptureDoor("+$addAmt refill", onClick = {
                    val cur = remainingText.trim().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                    remainingText = exactAmountText(cur + addAmt)
                    errorText = null
                })
            }
        }
        errorText?.let { CoreText(it, size = 12, color = colors.signalWarning) }
        CapturePrimary(
            text = "Save supply counter",
            onClick = {
                if (DoseUnit.fromCode(unitLabel)?.let { it.family != spec.unitFamily } == true) {
                    errorText = "Choose a matching unit, or add a vial with its strength."
                    return@CapturePrimary
                }
                val rem = remainingText.trim().toDoubleOrNull()
                val thr = if (thresholdText.isBlank()) 0.0 else thresholdText.trim().toDoubleOrNull()
                if (rem == null) {
                    errorText = "Enter how many $unitLabel are left."
                    return@CapturePrimary
                }
                if (thr == null || !rem.isFinite() || rem < 0.0 || !thr.isFinite() || thr < 0.0) {
                    errorText = "Enter non-negative finite numbers for remaining supply and low threshold."
                    return@CapturePrimary
                }
                onSaveInventory(PkInventoryItem(spec.id, unitLabel.trim().ifBlank { "doses" }, rem, thr, GooseSessionClocks.current().nowSec()))
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (counter != null) {
            CaptureSecondary(text = "Remove supply counter", onClick = { onDeleteInventory(spec.id) }, modifier = Modifier.fillMaxWidth())
        }
    }
}
