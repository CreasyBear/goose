package com.noop.ui.today

import android.content.Context
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.core.CoreCoach
import com.noop.ui.CoachBriefScheduler
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.GooseLogic
import com.noop.ui.normJournalKey
import java.net.URI
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONArray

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
    context: Context,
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

internal data class TodayCoachBriefDisplay(
    val overline: String,
    val headline: String,
    val unseen: Boolean,
)

internal fun resolveTodayCoachStripDisplay(
    latestNote: CoreCoach.Note?,
    storedBrief: String?,
    todayCard: CoreCoach.TodayCard?,
    unseen: Boolean,
): TodayCoachBriefDisplay? {
    val noteLine = latestNote?.let { note ->
        note.headline.trim().ifEmpty { CoachBriefScheduler.oneLineSummary(note.body, 110) }
    }?.takeIf { it.isNotBlank() }
    val briefLine = storedBrief?.takeIf { it.isNotBlank() }?.let {
        CoachBriefScheduler.oneLineSummary(it, 110)
    }
    return when {
        noteLine != null -> TodayCoachBriefDisplay("Coach · Morning brief", noteLine, unseen)
        briefLine != null -> TodayCoachBriefDisplay("Coach · Morning brief", briefLine, unseen)
        todayCard != null -> {
            val detail = todayCard.detail.trim().ifEmpty { todayCard.greeting.trim() }
            if (detail.isBlank()) null else TodayCoachBriefDisplay("Private Coach", detail, unseen)
        }
        else -> TodayCoachBriefDisplay("Private Coach", "Open Private Coach for daily readiness context", unseen)
    }
}

internal fun formatEvidenceSummary(
    evidence: List<String>,
    header: String? = null,
): String {
    if (evidence.isEmpty()) return header.orEmpty()
    val countLabel = if (evidence.size == 1) "Grounded in 1 source" else "Grounded in ${evidence.size} sources"
    val preview = evidence.take(3).joinToString(" · ") { it.trim() }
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
        val xf = if (span > 0.0) ((x - minX) / span).toFloat().coerceIn(0f, 1f) else idx.toFloat() / finite.lastIndex.toFloat()
        xf to y
    }
}

internal fun parseCoachJournalRefinementJson(
    raw: String,
    catalogCanonicals: List<String>,
    displayNamesByNorm: Map<String, String> = emptyMap(),
): List<JournalProposal> {
    val trimmed = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    val start = trimmed.indexOf('[')
    val end = trimmed.lastIndexOf(']')
    if (start < 0 || end <= start) return emptyList()
    val array = runCatching { JSONArray(trimmed.substring(start, end + 1)) }.getOrNull() ?: return emptyList()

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
        val numeric = if (obj.has("numeric") && !obj.isNull("numeric")) obj.optDouble("numeric").takeIf { it.isFinite() } else null
        val note = if (obj.has("note") && !obj.isNull("note")) obj.optString("note").trim().takeIf { it.isNotEmpty() } else null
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
    chargePct?.let { add("${GooseGlossary.RECOVERY} ${it.roundToInt()}%") }
    hrvMs?.let { h ->
        val base = hrv7d?.let { " (7d ${it.roundToInt()} ms)" }.orEmpty()
        add("HRV ${h.roundToInt()} ms$base")
    }
    restingHr?.let { r ->
        val base = rhr7d?.let { " (7d ${it.roundToInt()} bpm)" }.orEmpty()
        add("RHR $r bpm$base")
    }
    respRate?.let { add(String.format(Locale.US, "Resp %.1f ${GooseGlossary.BREATHS_PER_MIN_UNIT}", it)) }
    restPct?.let { add("Sleep performance ${it.roundToInt()}%") }
    if (driverLines.isNotEmpty()) add("Drivers: ${driverLines.take(4).joinToString("; ")}")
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
    if (ciLow != null && ciHigh != null) add(String.format(Locale.US, "95%% CI [%+.1f, %+.1f]", ciLow, ciHigh))
    add("${nYes}Y / ${nNo}N")
    add("Lag +${lagDays}d")
    add(if (fdrSignificant) "Statistically clear after multiple-comparison check" else "Unclear after multiple-comparison check")
    balanceSummary?.takeIf { it.isNotBlank() }?.let { add(it) }
}.joinToString(" · ")
