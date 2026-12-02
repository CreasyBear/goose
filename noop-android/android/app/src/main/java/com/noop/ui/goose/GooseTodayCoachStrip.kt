package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.core.CoreCoach
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachBriefScheduler
import com.noop.ui.CoachBriefSettings
import com.noop.ui.CoachTodayPrefs
import com.noop.ui.normJournalKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.URI
import java.util.Locale
import kotlin.math.roundToInt

// =============================================================================
// PURE PRIVATE COACH UI & GATE HELPERS (100% JVM-TESTABLE)
// =============================================================================

internal enum class CoachLanPreset(
    val label: String,
    val baseUrl: String,
    val defaultPort: Int,
) {
    OLLAMA_LOCAL("Ollama :11434", "http://localhost:11434/v1", 11434),
    LM_STUDIO_LOCAL("LM Studio :1234", "http://localhost:1234/v1", 1234),
}

internal fun buildLanPresetUrl(host: String, port: Int): String {
    val cleanHost = host.trim()
        .removePrefix("http://")
        .removePrefix("https://")
        .substringBefore('/')
        .substringBefore(':')
        .ifEmpty { "localhost" }
    return "http://$cleanHost:$port/v1"
}

internal fun isAllowedCustomCoachUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return false
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
    return when (scheme) {
        "https" -> true
        "http" -> AiCoach.isPrivateLanOrLoopback(host)
        else -> false
    }
}

internal fun isTodayCoachStripVisible(
    coachEnabled: Boolean,
    uiShown: Boolean,
    bannerEnabled: Boolean,
): Boolean = coachEnabled && uiShown && bannerEnabled

internal fun hasProviderKey(
    context: android.content.Context,
    provider: AiProvider,
): Boolean = AiKeyStore.read(context, provider) != null

internal fun isCoachConfigured(
    provider: AiProvider,
    hasKey: Boolean,
    customConnected: Boolean,
): Boolean = if (provider == AiProvider.CUSTOM) customConnected else hasKey

internal fun canOfferJournalCoachRefinement(
    coachEnabled: Boolean,
    consentGranted: Boolean,
    configured: Boolean,
): Boolean = coachEnabled && consentGranted && configured

internal fun canOfferContextualAskCoach(
    coachEnabled: Boolean,
    consentGranted: Boolean,
    configured: Boolean,
    cardAllowed: Boolean,
): Boolean = coachEnabled && consentGranted && configured && cardAllowed

internal fun formatCoachStatusSubtitle(
    coachEnabled: Boolean,
    provider: AiProvider,
    customConnected: Boolean,
    hasKey: Boolean,
): String {
    if (!coachEnabled) return "Off"
    return when (provider) {
        AiProvider.CUSTOM -> if (customConnected) "Local LAN" else "Local LAN · Setup"
        else -> if (hasKey) provider.displayName else "${provider.displayName} · Setup"
    }
}

internal data class TodayCoachStripDisplay(
    val overline: String,
    val headline: String,
    val unseen: Boolean,
)

internal fun resolveTodayCoachStripDisplay(
    latestNote: CoreCoach.Note?,
    storedBrief: String?,
    todayCard: CoreCoach.TodayCard?,
    unseen: Boolean,
): TodayCoachStripDisplay? {
    val noteLine = latestNote?.let { note ->
        note.headline.trim().ifEmpty { CoachBriefScheduler.oneLineSummary(note.body, 110) }
    }?.takeIf { it.isNotBlank() }
    val briefLine = storedBrief?.takeIf { it.isNotBlank() }?.let {
        CoachBriefScheduler.oneLineSummary(it, 110)
    }
    return when {
        noteLine != null -> TodayCoachStripDisplay(
            overline = "COACH · MORNING BRIEF",
            headline = noteLine,
            unseen = unseen,
        )
        briefLine != null -> TodayCoachStripDisplay(
            overline = "COACH · MORNING BRIEF",
            headline = briefLine,
            unseen = unseen,
        )
        todayCard != null -> {
            val detail = todayCard.detail.trim().ifEmpty { todayCard.greeting.trim() }
            if (detail.isBlank()) null
            else TodayCoachStripDisplay(
                overline = "PRIVATE COACH · LOCAL CONTEXT",
                headline = detail,
                unseen = unseen,
            )
        }
        else -> TodayCoachStripDisplay(
            overline = "PRIVATE COACH · LOCAL CONTEXT",
            headline = "Open Private Coach for daily readiness context",
            unseen = unseen,
        )
    }
}

internal fun formatEvidenceSummary(
    evidence: List<String>,
    header: String? = null,
): String {
    if (evidence.isEmpty()) return header.orEmpty()
    val countLabel = if (evidence.size == 1) "GROUNDED IN 1 SOURCE" else "GROUNDED IN ${evidence.size} SOURCES"
    val preview = evidence.take(3).joinToString(" · ") { it.trim().uppercase(Locale.US) }
    return if (preview.isNotEmpty()) "$countLabel · $preview" else countLabel
}

internal fun buildCoachChartTracePoints(
    points: List<Pair<Double, Double>>,
): List<Pair<Float, Double>> {
    val finite = points.filter { it.first.isFinite() && it.second.isFinite() }
    if (finite.isEmpty()) return emptyList()
    if (finite.size == 1) return listOf(0.5f to finite[0].second)
    val minX = finite.minOf { it.first }
    val maxX = finite.maxOf { it.first }
    val span = maxX - minX
    return finite.mapIndexed { idx, (x, y) ->
        val xf = if (span > 0.0) {
            ((x - minX) / span).toFloat().coerceIn(0f, 1f)
        } else {
            idx.toFloat() / finite.lastIndex.toFloat()
        }
        xf to y
    }
}

/**
 * Parses a strict JSON array emitted by Tier-2 Coach journal refinement:
 * `[{"canonical": "...", "yes": true, "numeric": null, "note": "..."}]`.
 * Matches strictly against [catalogCanonicals] via [normJournalKey] and tags every proposal
 * [JournalProposalOrigin.COACH] so the user always reviews before saving.
 */
internal fun parseCoachJournalRefinementJson(
    raw: String,
    catalogCanonicals: List<String>,
    displayNamesByNorm: Map<String, String> = emptyMap(),
): List<JournalProposal> {
    val trimmed = raw.trim()
        .removePrefix("```json")
        .removePrefix("```")
        .removeSuffix("```")
        .trim()
    val start = trimmed.indexOf('[')
    val end = trimmed.lastIndexOf(']')
    if (start < 0 || end <= start) return emptyList()
    val jsonSlice = trimmed.substring(start, end + 1)
    val array = runCatching { JSONArray(jsonSlice) }.getOrNull() ?: return emptyList()

    val canonicalByNorm = catalogCanonicals.associateBy { normJournalKey(it) }
    val proposals = mutableListOf<JournalProposal>()
    val seen = mutableSetOf<String>()

    for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val rawCanonical = obj.optString("canonical").trim()
        if (rawCanonical.isEmpty()) continue
        val norm = normJournalKey(rawCanonical)
        val matchedCanonical = canonicalByNorm[norm] ?: continue
        if (!seen.add(norm)) continue
        if (!obj.has("yes") || obj.isNull("yes")) continue
        val yes = obj.optBoolean("yes")
        val numeric = if (obj.has("numeric") && !obj.isNull("numeric")) {
            obj.optDouble("numeric").takeIf { it.isFinite() }
        } else {
            null
        }
        val note = if (obj.has("note") && !obj.isNull("note")) {
            obj.optString("note").trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        proposals += JournalProposal(
            canonical = matchedCanonical,
            displayName = displayNamesByNorm[norm]?.takeIf { it.isNotBlank() } ?: matchedCanonical,
            answeredYes = yes,
            numericValue = if (yes) numeric else null,
            noteSnippet = note,
            sourceClause = "Coach extraction",
            origin = JournalProposalOrigin.COACH,
        )
    }
    return proposals
}

internal fun buildSleepAskCoachSummary(
    dateLabel: String,
    restPct: Double?,
    asleepMin: Double?,
    inBedMin: Double?,
    deepMin: Double,
    remMin: Double,
    lightMin: Double,
    awakeMin: Double,
    efficiencyPct: Double?,
    hrvMs: Double?,
    restingHr: Int?,
): String = buildList {
    add("Sleep on $dateLabel")
    restPct?.let { add("Sleep performance ${it.roundToInt()}%") }
    asleepMin?.let { add("Asleep ${GooseLogic.formatDurationMinutes(it)}") }
    inBedMin?.let { add("In bed ${GooseLogic.formatDurationMinutes(it)}") }
    add("Deep ${GooseLogic.formatDurationMinutes(deepMin)}, REM ${GooseLogic.formatDurationMinutes(remMin)}, Light ${GooseLogic.formatDurationMinutes(lightMin)}, Awake ${GooseLogic.formatDurationMinutes(awakeMin)}")
    efficiencyPct?.let { add("Efficiency ${it.roundToInt()}%") }
    hrvMs?.let { add("Overnight HRV ${it.roundToInt()} ms") }
    restingHr?.let { add("Resting HR $it bpm") }
}.joinToString(" · ")

internal fun buildRecoveryAskCoachSummary(
    dateLabel: String,
    chargePct: Double?,
    hrvMs: Double?,
    hrv7d: Double?,
    restingHr: Int?,
    rhr7d: Double?,
    respRate: Double?,
    restPct: Double?,
    driverLines: List<String> = emptyList(),
): String = buildList {
    add("Recovery on $dateLabel")
    chargePct?.let { add("Charge ${it.roundToInt()}%") }
    hrvMs?.let { h ->
        val base = hrv7d?.let { " (7d ${it.roundToInt()} ms)" }.orEmpty()
        add("HRV ${h.roundToInt()} ms$base")
    }
    restingHr?.let { r ->
        val base = rhr7d?.let { " (7d ${it.roundToInt()} bpm)" }.orEmpty()
        add("RHR $r bpm$base")
    }
    respRate?.let { add(String.format(Locale.US, "Resp %.1f rpm", it)) }
    restPct?.let { add("Sleep performance ${it.roundToInt()}%") }
    if (driverLines.isNotEmpty()) {
        add("Drivers: ${driverLines.take(4).joinToString("; ")}")
    }
}.joinToString(" · ")

internal fun buildMetricAskCoachSummary(
    metricLabel: String,
    rangeLabel: String,
    meanText: String?,
    minText: String?,
    maxText: String?,
    deltaText: String?,
    sampleCount: Int?,
): String = buildList {
    add("$metricLabel ($rangeLabel)")
    meanText?.let { add("Mean $it") }
    if (minText != null && maxText != null) add("Range $minText – $maxText")
    deltaText?.takeIf { it.isNotBlank() }?.let { add("Delta $it") }
    sampleCount?.takeIf { it > 0 }?.let { add("n=$it") }
}.joinToString(" · ")

internal fun buildJournalImpactAskCoachSummary(
    displayTitle: String,
    outcome: String,
    effectDelta: Double,
    ciLow: Double?,
    ciHigh: Double?,
    nYes: Int,
    nNo: Int,
    lagDays: Int,
    fdrSignificant: Boolean,
    balanceSummary: String?,
): String = buildList {
    add("Journal observational cohort: $displayTitle → $outcome")
    add(String.format(Locale.US, "Effect %+.1f", effectDelta))
    if (ciLow != null && ciHigh != null) {
        add(String.format(Locale.US, "95%% CI [%+.1f, %+.1f]", ciLow, ciHigh))
    }
    add("${nYes}Y / ${nNo}N")
    add("Lag +${lagDays}d")
    add(if (fdrSignificant) "BY-FDR significant" else "BY-FDR not significant")
    balanceSummary?.takeIf { it.isNotBlank() }?.let { add(it) }
}.joinToString(" · ")

// =============================================================================
// OPT-IN TODAY COACH STRIP (0 dp & ZERO JNI/NETWORK WHEN COACH IS OFF)
// =============================================================================

private data class TodayCoachStripState(
    val display: TodayCoachStripDisplay,
)

/**
 * Whisper-quiet 2-line Today Coach strip placed directly beneath `GooseDailyRhythm`.
 *
 * Strictly gated on `NoopPrefs.coachEnabled(ctx) && CoachTodayPrefs.shown(ctx) && CoachTodayPrefs.banner(ctx)`.
 * Renders `0 dp` and makes ZERO `CoreCoach` / JNI / network calls when Coach is OFF.
 * When enabled, reads only local SQLite (`CoreCoach.notes(1)`, `CoreCoach.todayCard()`, `CoreCoach.unseen()`)
 * and cached `CoachBriefSettings.storedBrief` on `Dispatchers.IO` — never firing an LLM request on open.
 */
@Composable
fun GooseTodayCoachStrip(
    onOpenCoach: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // Observe pref revisions so flipping Coach or Today Banner toggles updates immediately.
    @Suppress("UNUSED_VARIABLE")
    val todayPrefsRev = CoachTodayPrefs.version
    @Suppress("UNUSED_VARIABLE")
    val barCoachEnabled = BottomBarStyleStore.coachEnabled

    if (!isTodayCoachStripVisible(
            coachEnabled = NoopPrefs.coachEnabled(context),
            uiShown = CoachTodayPrefs.shown(context),
            bannerEnabled = CoachTodayPrefs.banner(context),
        )
    ) {
        return
    }

    val tokens = GooseTheme.tokens
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var stripState by remember { mutableStateOf<TodayCoachStripState?>(null) }

    LaunchedEffect(coreRevision) {
        val loaded = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                val latestNote = CoreCoach.notes(days = 1).firstOrNull()
                val todayCard = CoreCoach.todayCard()
                val unseen = CoreCoach.unseen()
                val storedBrief = CoachBriefSettings.from(context).storedBrief
                resolveTodayCoachStripDisplay(
                    latestNote = latestNote,
                    storedBrief = storedBrief,
                    todayCard = todayCard,
                    unseen = unseen,
                )?.let { TodayCoachStripState(it) }
            }.getOrNull()
        }
        stripState = loaded
    }

    val display = stripState?.display ?: return

    Spacer(Modifier.height(14.dp))
    GooseQuietSlab(
        modifier = modifier,
        onClick = onOpenCoach,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = display.overline,
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = display.headline,
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (display.unseen) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(tokens.contentPrimary),
                    )
                }
                Text(
                    text = "OPEN ›",
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }
    }
}

// =============================================================================
// SHARED CONTEXTUAL "ASK COACH" PORTAL GATE & HAIRLINE ROW
// =============================================================================

/**
 * Off-main gate for contextual `"Ask Coach"` hairline rows.
 * Immediately returns `false` with ZERO JNI/DB/network calls when `NoopPrefs.coachEnabled` is `false`.
 */
@Composable
internal fun rememberAskCoachAllowed(): Boolean {
    val context = LocalContext.current
    @Suppress("UNUSED_VARIABLE")
    val barCoachEnabled = BottomBarStyleStore.coachEnabled
    val enabled = NoopPrefs.coachEnabled(context)
    if (!enabled) return false

    var allowed by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) {
        allowed = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val consentGranted = AiKeyStore.readConsent(context)
                val provider = AiKeyStore.readProvider(context)
                val configured = isCoachConfigured(
                    provider = provider,
                    hasKey = hasProviderKey(context, provider),
                    customConnected = AiKeyStore.readCustomConnected(context),
                )
                if (!consentGranted || !configured) {
                    false
                } else {
                    CoreRead.open(context)
                    canOfferContextualAskCoach(
                        coachEnabled = true,
                        consentGranted = true,
                        configured = true,
                        cardAllowed = CoreCoach.cardAllowed(),
                    )
                }
            }.getOrDefault(false)
        }
    }
    return allowed
}

@Composable
internal fun GooseAskCoachRow(
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    GooseHairlineRow(
        icon = Icons.Rounded.AutoAwesome,
        iconTint = tokens.contentSecondary,
        title = title,
        subtitle = subtitle,
        trailingText = "COACH",
        trailingColor = tokens.contentSecondary,
        onClick = onClick,
        modifier = modifier,
    )
}
