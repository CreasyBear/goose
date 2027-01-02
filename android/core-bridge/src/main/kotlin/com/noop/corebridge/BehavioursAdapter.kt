package com.noop.corebridge

import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalImpactEngine
import com.noop.core.CoreRuntime
import com.noop.core.CoreStoreError
import com.noop.core.DeviceId
import com.noop.core.DistinctQuestionsRequest
import com.noop.core.LogicalDay
import com.noop.core.MetricKey
import com.noop.core.MetricSeriesRequest
import com.noop.core.Result
import com.noop.core.StorePort
import com.noop.core.WeekZone
import com.noop.biohack.DatedMetric
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.TrialRecord
import com.noop.readmodel.BehaviourImpactProjection
import com.noop.readmodel.BehaviourImpactPreviews
import com.noop.readmodel.BehaviourImpactRequest
import com.noop.readmodel.BehavioursProjection
import com.noop.readmodel.BehavioursRequest
import com.noop.readmodel.CheckInChange
import com.noop.readmodel.CheckInReceipt
import com.noop.readmodel.TrialCommand
import com.noop.readmodel.TrialOutcome
import com.noop.readmodel.TrialPhaseProgress
import com.noop.readmodel.TrialReceipt
import com.noop.readmodel.TrialsProjection
import com.noop.readmodel.TrialsRequest
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Typed `:core-bridge` adapter for Journal Behaviours, longitudinal Behaviour Impact, and N-of-1 Trials
 * (`DC-P3FBW-179`, `DC-P3FBW-182`, `DC-P3FBW-185`).
 *
 * Composes existing admitted `CoreRuntime` / `StorePort` selectors without adding raw JNI ops so 3-way
 * store-latch parity remains intact. Public signatures expose only pure `:readmodel` and `:core-bridge`
 * value types (`Result<*, CoreStoreError>`), with zero `JSONObject`, SQLite, or Android `Context` leaks.
 */
public object BehavioursAdapter {

    public const val JOURNAL_NATIVE_SOURCE: String = "noop-journal"
    public const val DAILY_NOTE_CANONICAL: String = "Daily note"
    public const val AUTO_FROM_DOSES_PROVENANCE: String = "Auto from Doses"
    public const val MIN_IMPACT_GROUP_SIZE: Int = BehaviourImpactRequest.NIGHTS_PER_ARM
    private const val BIO_ROLLOVER_HOUR: Int = 4

    /**
     * Live process admission generation provider bound by `:app` (`ProcessWriterAdmission.currentGeneration()`).
     * Validated separately from data `sourceRevision` (`CoreRuntime.readerScopeSnapshot().revision` or
     * `SqliteBiohackStore.journalRevision()`).
     */
    @Volatile
    public var hostGenerationProvider: (() -> Long)? = null

    /**
     * Optional session-scoped biohack journal SQLite path resolver bound by `:app` so session tokens
     * (`"live"`, strap IDs) resolve to the admitted biohack journal DB path when not passed directly.
     */
    @Volatile
    public var hostJournalPathProvider: ((sessionId: String) -> String?)? = null

    /**
     * Optional host owner for custom question persistence. Otherwise use the admitted journal.
     */
    @Volatile
    public var hostCustomBehaviourWriter: ((sessionId: String, prompt: String, isNumeric: Boolean, unit: String?) -> Boolean)? = null

    /**
     * Optional host recurring-defaults reader (`normalizedQuestion -> answeredYes`) used when `apply_defaults`
     * is invoked without inline `question=true|false` pairs in `CheckInChange.canonicalIds`.
     */
    @Volatile
    public var hostRecurringDefaultsProvider: ((sessionId: String) -> Map<String, Boolean>)? = null

    /** Optional host serialized `journalCatalog` JSON provider forwarded to `journal.insertIfAbsent` for alias safety. */
    @Volatile
    public var hostCatalogJsonProvider: ((sessionId: String) -> String?)? = null

    /** Installed with CoreRuntime's process-wide permit. The block never suspends or switches threads. */
    @Volatile
    public var journalGate: ((() -> String?) -> String?)? = null

    /** Optional deterministic test seam overriding `CoreRuntime.available` / `CoreRuntime.running`. */
    @Volatile
    public var runtimeAvailableOverride: (() -> Boolean)? = null

    /** Optional deterministic test seam intercepting raw `CoreRuntime.call` / `callAdmitted` wire invocations. */
    @Volatile
    public var runtimeCallOverride: ((op: String, argsJson: String) -> String?)? = null

    public fun currentHostGeneration(): Long = hostGenerationProvider?.invoke() ?: 0L

    public fun resetForTest() {
        hostGenerationProvider = null
        hostJournalPathProvider = null
        hostCustomBehaviourWriter = null
        hostRecurringDefaultsProvider = null
        hostCatalogJsonProvider = null
        runtimeAvailableOverride = null
        runtimeCallOverride = null
    }

    public val STARTER_10_QUESTIONS: List<String> = listOf(
        "Did you drink any alcohol?",
        "Did you have caffeine late in the day?",
        "Did you view a screen in bed?",
        "Did you eat close to bedtime?",
        "Did you feel stressed?",
        "Did you use a sauna?",
        "Did you share your bed?",
        "Did you feel sick or ill?",
        "Did you take magnesium?",
        "Did you read before bed?",
    )

    public val STARTER_13_QUESTIONS: List<String> = listOf(
        "Did you eat breakfast?",
        "Did you meet your protein goal?",
        "Did you get daylight before noon?",
    ) + STARTER_10_QUESTIONS

    private val DEFAULT_DISPLAY_LABELS: Map<String, String> = mapOf(
        normalizeKey("Did you eat breakfast?") to "Ate breakfast",
        normalizeKey("Did you meet your protein goal?") to "Protein goal",
        normalizeKey("Did you get daylight before noon?") to "Daylight before noon",
        normalizeKey("Did you drink any alcohol?") to "Alcohol",
        normalizeKey("Did you have caffeine late in the day?") to "Late caffeine",
        normalizeKey("Did you view a screen in bed?") to "Screen in bed",
        normalizeKey("Did you eat close to bedtime?") to "Late meal",
        normalizeKey("Did you feel stressed?") to "Stressed",
        normalizeKey("Did you use a sauna?") to "Sauna",
        normalizeKey("Did you share your bed?") to "Shared bed",
        normalizeKey("Did you feel sick or ill?") to "Sick or ill",
        normalizeKey("Did you take magnesium?") to "Magnesium",
        normalizeKey("Did you read before bed?") to "Read before bed",
        normalizeKey("Late meal, after 20:00") to "Late meal, after 20:00",
    )

    public data class DoseIntakeFact(
        val id: String,
        val compoundId: String,
        val amount: Double?,
        val unit: String,
        val takenAtEpochSec: Long,
        val utcOffsetSeconds: Int? = null,
    )

    public data class DerivedDoseBehaviour(
        val id: String,
        val title: String,
        val dayIso: String,
        val detail: String,
        val doseIds: List<String>,
        val provenance: String = AUTO_FROM_DOSES_PROVENANCE,
    )

    private class DoseDerivationRule(
        val id: String,
        val title: String,
        val replacesQuestions: List<String>,
        val matchesCompound: (String) -> Boolean,
    )

    private val DOSE_DERIVATION_RULES: List<DoseDerivationRule> = listOf(
        DoseDerivationRule(
            id = "caffeine",
            title = "Caffeine",
            replacesQuestions = listOf("Did you have caffeine late in the day?"),
        ) { slug -> slug == "caffeine" || slug.startsWith("caffeine_") },
        DoseDerivationRule(
            id = "alcohol",
            title = "Alcohol",
            replacesQuestions = listOf("Did you drink any alcohol?"),
        ) { slug -> slug == "ethanol" || slug == "alcohol" || slug.startsWith("ethanol_") },
        DoseDerivationRule(
            id = "magnesium",
            title = "Magnesium",
            replacesQuestions = listOf("Did you take magnesium?"),
        ) { slug -> slug.startsWith("magnesium") },
        DoseDerivationRule(
            id = "melatonin",
            title = "Melatonin",
            replacesQuestions = emptyList(),
        ) { slug -> slug.startsWith("melatonin") },
        DoseDerivationRule(
            id = "nicotine",
            title = "Nicotine",
            replacesQuestions = emptyList(),
        ) { slug -> slug.startsWith("nicotine") },
        DoseDerivationRule(
            id = "glp1",
            title = "GLP-1",
            replacesQuestions = emptyList(),
        ) { slug ->
            slug.startsWith("tirzepatide") ||
                slug.startsWith("semaglutide") ||
                slug.startsWith("retatrutide") ||
                slug.startsWith("liraglutide")
        },
    )

    public val replacedQuestionKeys: Set<String> =
        DOSE_DERIVATION_RULES.flatMap { it.replacesQuestions }.map(::normalizeWordKey).toSet()

    public val derivedBehaviourKeys: Set<String> =
        DOSE_DERIVATION_RULES.map { it.id }.toSet()

    public fun normalizeKey(raw: String): String = buildString {
        var prevSpace = true
        for (c in raw) {
            if (c.isWhitespace()) {
                if (!prevSpace) append(' ')
                prevSpace = true
            } else {
                append(c)
                prevSpace = false
            }
        }
    }.trim().lowercase(Locale.US)

    public fun normalizeWordKey(raw: String): String =
        raw.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), " ").trim()

    public fun isDailyNoteKey(raw: String): Boolean =
        normalizeKey(raw) == normalizeKey(DAILY_NOTE_CANONICAL)

    public fun biologicalDayOf(epochSec: Long, zone: ZoneId): LocalDate {
        val zoned = Instant.ofEpochSecond(epochSec).atZone(zone)
        val localDate = zoned.toLocalDate()
        return if (zoned.toLocalTime().isBefore(LocalTime.of(BIO_ROLLOVER_HOUR, 0))) {
            localDate.minusDays(1)
        } else {
            localDate
        }
    }

    public fun formatExactDoseAmount(value: Double): String {
        if (!value.isFinite()) return "0"
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }

    public fun formatClock24(epochSec: Long, zone: ZoneId): String {
        val lt = Instant.ofEpochSecond(epochSec).atZone(zone).toLocalTime()
        return String.format(Locale.US, "%02d:%02d", lt.hour, lt.minute)
    }

    private fun canonicalCompoundSlug(compoundId: String): String =
        compoundId.trim().lowercase(Locale.US).replace('-', '_').replace(' ', '_')

    /**
     * Derives read-only `Auto from Doses` rows strictly for [dayIso] (`04:00` biological day in [zone]).
     * Suppresses manual check-in questions ONLY when an actual matching dose exists on that day;
     * removing or undoing the dose restores the manual question and its stored answer (`DC-P3FBW-215, 222`).
     */
    public fun deriveDoseBehaviours(
        doses: List<DoseIntakeFact>,
        dayIso: String,
        zone: ZoneId,
    ): List<DerivedDoseBehaviour> {
        val matchingDay = doses
            .filter { biologicalDayOf(it.takenAtEpochSec, zone).toString() == dayIso }
            .sortedBy { it.takenAtEpochSec }
        return DOSE_DERIVATION_RULES.mapNotNull { rule ->
            val hits = matchingDay.filter { rule.matchesCompound(canonicalCompoundSlug(it.compoundId)) }
            if (hits.isEmpty()) return@mapNotNull null
            val detail = hits.joinToString(" \u00B7 ") { dose ->
                val amt = dose.amount?.let { "${formatExactDoseAmount(it)} ${dose.unit}" } ?: "Amount not logged"
                "$amt ${formatClock24(dose.takenAtEpochSec, zone)}"
            }
            DerivedDoseBehaviour(
                id = rule.id,
                title = rule.title,
                dayIso = dayIso,
                detail = detail,
                doseIds = hits.map { it.id },
            )
        }
    }

    public fun isAnsweredByDerivedDoses(
        canonical: String,
        derived: List<DerivedDoseBehaviour>,
    ): Boolean {
        val key = normalizeWordKey(canonical)
        return derived.any { item ->
            val rule = DOSE_DERIVATION_RULES.firstOrNull { it.id == item.id } ?: return@any false
            key == normalizeWordKey(rule.title) ||
                key == rule.id ||
                rule.replacesQuestions.any { normalizeWordKey(it) == key }
        }
    }

    public fun isAnsweredByDerivedRuleIds(
        canonical: String,
        derivedRuleIds: Collection<String>,
    ): Boolean {
        if (derivedRuleIds.isEmpty()) return false
        val key = normalizeWordKey(canonical)
        return derivedRuleIds.any { rawId ->
            val head = rawId.substringBefore('|').trim()
            val normalizedRule = canonicalCompoundSlug(head.substringBefore('@').substringAfter(':', head))
            val rule = DOSE_DERIVATION_RULES.firstOrNull {
                it.id == normalizedRule || it.matchesCompound(normalizedRule)
            } ?: return@any false
            key == normalizeWordKey(rule.title) ||
                key == rule.id ||
                rule.replacesQuestions.any { normalizeWordKey(it) == key }
        }
    }

    public fun displayLabelFor(canonical: String, explicitDisplay: String? = null): String {
        val cleanExplicit = explicitDisplay?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanExplicit != null) return cleanExplicit
        return DEFAULT_DISPLAY_LABELS[normalizeKey(canonical)] ?: canonical.trim()
    }

    /**
     * Pure deterministic catalogue + check-in projection shared by [behaviours] and host state mappers.
     *
     * Strictly requires `request.numericAnswers` (when non-empty) to align 1-to-1 with `request.nativeKeys`,
     * keying every answer by canonical question ID and rejecting unaligned arrays instead of mapping onto
     * unrelated questions.
     */
    public fun projectBehavioursPure(
        request: BehavioursRequest,
        hiddenKeys: Set<String> = emptySet(),
        defaultKeys: List<String> = emptyList(),
        answersByNormalizedKey: Map<String, Double?> = emptyMap(),
        labelsByNormalizedKey: Map<String, String> = emptyMap(),
    ): BehavioursProjection {
        if (request.numericAnswers.isNotEmpty() && request.numericAnswers.size != request.nativeKeys.size) {
            throw IllegalArgumentException(
                "BehavioursRequest.numericAnswers (${request.numericAnswers.size}) must align 1:1 with nativeKeys (${request.nativeKeys.size})",
            )
        }

        val starters = if (request.union13) STARTER_13_QUESTIONS else STARTER_10_QUESTIONS
        val activeDerivedRuleIds = ArrayList<String>()
        val derivedDisplayIds = ArrayList<String>()
        val seenDerivedRules = HashSet<String>()
        for (token in request.doseIds) {
            val head = token.substringBefore('|').trim()
            val slug = canonicalCompoundSlug(head.substringBefore('@').substringAfter(':', head))
            val matchedRule = DOSE_DERIVATION_RULES.firstOrNull { it.id == slug || it.matchesCompound(slug) } ?: continue
            if (seenDerivedRules.add(matchedRule.id)) {
                activeDerivedRuleIds.add(matchedRule.id)
                derivedDisplayIds.add(if ('|' in token) token else matchedRule.id)
            }
        }

        val effectiveHidden = HashSet<String>(hiddenKeys.map(::normalizeKey))
        val effectiveDefaults = LinkedHashSet<String>(defaultKeys)
        val effectiveLabels = LinkedHashMap<String, String>(labelsByNormalizedKey)
        val parsedStoredKeys = ArrayList<String>(request.storedKeys.size)
        for (rawStored in request.storedKeys) {
            if ('|' in rawStored) {
                val segments = rawStored.split('|')
                val canonical = segments.first().trim()
                val norm = normalizeKey(canonical)
                if (norm.isNotEmpty() && !isDailyNoteKey(canonical)) {
                    parsedStoredKeys.add(canonical)
                    for (seg in segments.drop(1)) {
                        when {
                            seg.equals("hidden=true", ignoreCase = true) -> effectiveHidden.add(norm)
                            seg.equals("default=true", ignoreCase = true) -> effectiveDefaults.add(canonical)
                            seg.equals("default=false", ignoreCase = true) -> effectiveDefaults.add("$canonical=false")
                            seg.startsWith("label=", ignoreCase = true) -> {
                                val lbl = seg.substringAfter('=').trim()
                                if (lbl.isNotEmpty()) effectiveLabels[norm] = lbl
                            }
                        }
                    }
                }
            } else {
                parsedStoredKeys.add(rawStored)
            }
        }

        val orderedCandidates = ArrayList<String>()
        val seen = HashSet<String>()
        fun consider(raw: String) {
            val trimmed = raw.trim()
            val norm = normalizeKey(trimmed)
            if (norm.isEmpty() || isDailyNoteKey(trimmed)) return
            if (seen.add(norm)) orderedCandidates.add(trimmed)
        }

        val storedByNorm = LinkedHashMap<String, String>()
        for (stored in parsedStoredKeys) {
            val trimmed = stored.trim()
            val norm = normalizeKey(trimmed)
            if (norm.isNotEmpty() && !isDailyNoteKey(trimmed) && norm !in storedByNorm) {
                storedByNorm[norm] = trimmed
            }
        }
        for (candidate in request.importedKeys + starters + request.nativeKeys) {
            val trimmed = candidate.trim()
            val norm = normalizeKey(trimmed)
            if (norm.isEmpty() || isDailyNoteKey(trimmed)) continue
            consider(storedByNorm[norm] ?: trimmed)
        }
        for (stored in parsedStoredKeys) {
            consider(stored)
        }

        val hiddenIds = orderedCandidates.filter { normalizeKey(it) in effectiveHidden }
        val visibleManual = orderedCandidates.filter { candidate ->
            normalizeKey(candidate) !in effectiveHidden &&
                !isAnsweredByDerivedRuleIds(candidate, activeDerivedRuleIds)
        }

        // Join the paired native IDs before any display ordering, hiding or dose suppression.
        val resolvedAnswersMap = LinkedHashMap<String, Double>()
        if (request.numericAnswers.isNotEmpty()) {
            for ((id, value) in request.nativeKeys.zip(request.numericAnswers)) {
                if (value == null) continue
                val key = normalizeKey(id)
                require(key.isNotEmpty() && !isDailyNoteKey(id) && value.isFinite())
                require(resolvedAnswersMap.put(key, value) == null) { "Duplicate canonical answer" }
            }
        }
        // A persisted answer takes precedence over an earlier host snapshot.
        for ((id, value) in answersByNormalizedKey) {
            if (value != null) {
                require(value.isFinite())
                resolvedAnswersMap[normalizeKey(id)] = value
            }
        }

        val answers = visibleManual.map { id -> resolvedAnswersMap[normalizeKey(id)] }
        val labels = visibleManual.map { id ->
            displayLabelFor(id, effectiveLabels[normalizeKey(id)])
        }
        val answeredCount = answers.count { it != null }
        val nextId = visibleManual.indices.firstOrNull { answers[it] == null }?.let { visibleManual[it] }
        val resolvedDefaults = effectiveDefaults.filter { defKey ->
            val norm = normalizeKey(defKey.substringBefore('='))
            visibleManual.any { normalizeKey(it) == norm }
        }

        return BehavioursProjection(
            generation = request.generation,
            sourceRevision = request.sourceRevision,
            dayISO = request.dayISO,
            zoneID = request.zoneID,
            source = request.sessionId.ifBlank { null },
            missingReasons = emptyList(),
            orderedIds = visibleManual,
            labels = labels,
            hiddenIds = hiddenIds,
            answers = answers,
            answered = answeredCount,
            total = visibleManual.size,
            derivedIds = derivedDisplayIds,
            defaultIds = resolvedDefaults,
            nextId = nextId,
        )
    }

    public override fun toString(): String = "BehavioursAdapter"

    public suspend fun behaviours(
        request: BehavioursRequest,
    ): Result<BehavioursProjection, CoreStoreError> = bridgeCall {
        val day = parseIsoDayOrInvalid(request.dayISO)
        val zone = parseZoneOrInvalid(request.zoneID)
        validateHostGeneration(request.generation)

        val preSupplied = request.importedKeys.isNotEmpty() ||
            request.storedKeys.isNotEmpty() ||
            request.nativeKeys.isNotEmpty() ||
            request.sessionId == "sample" ||
            request.sessionId == "synthetic"

        if (!isRuntimeAvailable() || !isRuntimeRunning()) {
            if (preSupplied) {
                return@bridgeCall projectBehavioursPure(request).copy(
                    generation = resolveActiveGeneration(request.generation),
                    zoneID = zone.id,
                )
            }
            throw BridgeFailure(CoreStoreError.Unavailable)
        }

        val startSnap = CoreRuntime.readerScopeSnapshot()

        val importedKeys = if (request.importedKeys.isNotEmpty()) {
            request.importedKeys
        } else if (CoreRuntime.running && startSnap.scope.activeDeviceId.isNotBlank()) {
            val reply = StorePort.distinctQuestions(
                DistinctQuestionsRequest(devices = listOf(DeviceId(startSnap.scope.activeDeviceId))),
            )
            when (reply) {
                is Result.Ok -> reply.value.value.map { it.value }
                is Result.Err -> throw BridgeFailure(reply.error)
            }
        } else {
            emptyList()
        }

        val nativeKeysFromStore = if (request.nativeKeys.isNotEmpty()) {
            request.nativeKeys
        } else if (CoreRuntime.running) {
            val reply = StorePort.distinctQuestions(
                DistinctQuestionsRequest(devices = listOf(DeviceId(JOURNAL_NATIVE_SOURCE))),
            )
            when (reply) {
                is Result.Ok -> reply.value.value.map { it.value }.sorted()
                is Result.Err -> throw BridgeFailure(reply.error)
            }
        } else {
            emptyList()
        }

        val answersByKey = LinkedHashMap<String, Double?>()
        val numericKeys = mutableSetOf<String>()
        var dayNoteSummary: String? = null
        val dayEntriesRaw = invokeRuntimeCall(
            "journal.day",
            JSONObject().put("from", day.toString()).put("to", day.toString()).toString(),
        ) ?: throw BridgeFailure(CoreStoreError.Storage)

        val journalEntries = parseJournalDayRows(dayEntriesRaw, day, day)
        for (row in journalEntries) {
            if (isDailyNoteKey(row.question)) {
                dayNoteSummary = row.notes?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                val norm = normalizeKey(row.question)
                if (row.numericValue != null) numericKeys.add(norm)
                answersByKey[norm] = row.numericValue ?: if (row.answeredYes) 1.0 else 0.0
            }
        }

        // Load custom behaviours and biological-day dose derivations from admitted biohack DB when resolvable.
        val dbPath = resolveBiohackDbPath(request.sessionId)
        val extraStoredKeys = ArrayList(request.storedKeys)
        val extraLabels = LinkedHashMap<String, String>()
        val extraHidden = HashSet<String>()
        var effectiveDoseIds = request.doseIds
        if (dbPath != null) {
            val weekZone = WeekZone.of(zone, day)
            val nowSec = if (request.nowSec > 0L) request.nowSec else Instant.now().epochSecond
            val customReply = runCatching {
                callBiohackJson(
                    dbPath = dbPath,
                    generation = request.generation,
                    nowSec = nowSec,
                    zone = weekZone,
                    op = "biohack.behaviourRead",
                    writing = false,
                ) {
                    put("activeOnly", false)
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            val customPayloads = customReply?.optJSONArray("payloadsJson")
            if (customPayloads != null) {
                for (i in 0 until customPayloads.length()) {
                    val itemObj = JSONObject(customPayloads.getString(i))
                    val prompt = itemObj.optString("prompt", itemObj.optString("title", "")).trim()
                    val title = itemObj.optString("title", prompt).trim()
                    val active = itemObj.optBoolean("active", true)
                    val unit = itemObj.optString("unit", "").trim()
                    val kind = itemObj.optString("answerKind", "TOGGLE")
                    if (prompt.isNotEmpty() && !isDailyNoteKey(prompt)) {
                        extraStoredKeys.add(prompt)
                        val norm = normalizeKey(prompt)
                        if (kind == "COUNT") numericKeys.add(norm)
                        val labelWithUnit = if (kind == "COUNT" && unit.isNotEmpty() && !title.contains("($unit)")) {
                            "$title ($unit)"
                        } else {
                            title
                        }
                        if (labelWithUnit.isNotEmpty()) extraLabels[norm] = labelWithUnit
                        if (!active) extraHidden.add(norm)
                    }
                }
            }

            if (effectiveDoseIds.isEmpty()) {
                val bioStart = day.atTime(BIO_ROLLOVER_HOUR, 0).atZone(zone).toEpochSecond()
                val bioEnd = day.plusDays(1).atTime(BIO_ROLLOVER_HOUR, 0).atZone(zone).toEpochSecond() - 1L
                val dosesReply = runCatching {
                    callBiohackJson(
                        dbPath = dbPath,
                        generation = request.generation,
                        nowSec = nowSec,
                        zone = weekZone,
                        op = "biohack.doseRead.window",
                        writing = false,
                    ) {
                        put("startEpochSec", bioStart)
                        put("endEpochSec", bioEnd)
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                val dosePayloads = dosesReply?.optJSONArray("payloadsJson")
                if (dosePayloads != null) {
                    val facts = ArrayList<DoseIntakeFact>(dosePayloads.length())
                    for (i in 0 until dosePayloads.length()) {
                        val dObj = JSONObject(dosePayloads.getString(i))
                        val unknown = dObj.optBoolean("doseUnknown", false)
                        val amount = when {
                            unknown -> null
                            dObj.has("doseAmount") && !dObj.isNull("doseAmount") -> dObj.getDouble("doseAmount")
                            dObj.has("doseMg") && !dObj.isNull("doseMg") -> dObj.getDouble("doseMg")
                            else -> null
                        }
                        val unitCode = dObj.optString("doseUnit", "MG")
                        val unitSymbol = when (unitCode.uppercase(Locale.US)) {
                            "MCG", "UG" -> "mcg"
                            "G", "GM" -> "g"
                            "ML" -> "mL"
                            "IU" -> "IU"
                            else -> "mg"
                        }
                        facts.add(
                            DoseIntakeFact(
                                id = dObj.getString("id"),
                                compoundId = dObj.getString("compoundId"),
                                amount = amount,
                                unit = unitSymbol,
                                takenAtEpochSec = dObj.getLong("takenAtEpochSec"),
                                utcOffsetSeconds = if (dObj.has("utcOffsetSeconds") && !dObj.isNull("utcOffsetSeconds")) {
                                    dObj.getInt("utcOffsetSeconds")
                                } else {
                                    null
                                },
                            ),
                        )
                    }
                    effectiveDoseIds = deriveDoseBehaviours(facts, day.toString(), zone).map { derived ->
                        "${derived.id}|${derived.title}|${derived.provenance}|${derived.detail}"
                    }
                }
            }
        }

        val endSnap = CoreRuntime.readerScopeSnapshot()
        if (endSnap != startSnap) {
            throw BridgeFailure(CoreStoreError.Stale)
        }
        validateHostGeneration(request.generation)

        val liveRevision = endSnap.revision
        // Include new journal questions even when the catalogue was loaded before the write.
        val knownKeys = (importedKeys + nativeKeysFromStore + extraStoredKeys.map { it.substringBefore('|') })
            .mapTo(mutableSetOf(), ::normalizeKey)
        for (row in journalEntries) {
            if (!isDailyNoteKey(row.question) && '|' !in row.question && knownKeys.add(normalizeKey(row.question))) {
                extraStoredKeys.add(row.question)
            }
        }
        val effectiveRequest = request.copy(
            generation = resolveActiveGeneration(request.generation),
            sourceRevision = liveRevision,
            importedKeys = importedKeys,
            storedKeys = extraStoredKeys,
            nativeKeys = if (request.numericAnswers.isNotEmpty()) request.nativeKeys else nativeKeysFromStore,
            doseIds = effectiveDoseIds,
        )
        val projected = projectBehavioursPure(
            request = effectiveRequest,
            hiddenKeys = extraHidden,
            answersByNormalizedKey = answersByKey,
            labelsByNormalizedKey = extraLabels,
        )
        val reasons = buildList {
            addAll(projected.missingReasons)
            dayNoteSummary?.let { add("note:$it") }
            for (id in projected.orderedIds) {
                if (normalizeKey(id) in numericKeys) add("numeric:$id")
            }
        }
        projected.copy(
            generation = resolveActiveGeneration(request.generation),
            sourceRevision = liveRevision,
            zoneID = zone.id,
            missingReasons = reasons,
        )
    }

    public suspend fun behaviourImpact(
        request: BehaviourImpactRequest,
    ): Result<BehaviourImpactProjection, CoreStoreError> = bridgeCall {
        if (request.questionId.isBlank() || request.outcome.isBlank()) {
            throw BridgeFailure(CoreStoreError.Invalid)
        }
        val history = impactHistory(request.generation, request.sessionId, request.dayISO, request.zoneID)
        val metric = resolveCoreMetricKey(request.outcome)
        val wire = BehaviourImpactRequest.outcomes.first { resolveCoreMetricKey(it.second) == metric }.second
        val family = history.evaluate(requiredOutcome = wire)
        val projection = family.project(
            request.copy(sourceRevision = history.snapshot.revision, outcome = wire),
            history.snapshot.scope.activeDeviceId.ifBlank { request.sessionId },
        )
        history.validate(request.generation)
        projection
    }

    /** One journal window and one series per outcome, even when the behaviour picker has many entries. */
    public suspend fun behaviourImpactPreviews(
        request: BehavioursRequest,
        questions: List<String>,
    ): Result<BehaviourImpactPreviews, CoreStoreError> = bridgeCall {
        val history = impactHistory(request.generation, request.sessionId, request.dayISO, request.zoneID)
        if (history.snapshot.revision != request.sourceRevision) throw BridgeFailure(CoreStoreError.Stale)
        val family = history.evaluate()
        val projections = questions.associateWith { question ->
            family.outcomes.keys.associateWith { wire ->
                family.project(
                    BehaviourImpactRequest(
                        request.generation, request.sessionId, request.sourceRevision, request.nowSec,
                        request.dayISO, request.zoneID, question, wire, BehaviourImpactRequest.FOLLOWING_NIGHT, emptyList(),
                    ),
                    history.snapshot.scope.activeDeviceId.ifBlank { request.sessionId },
                )
            }
        }
        history.validate(request.generation)
        val days = history.answers.map { it.date }.distinct().count()
        BehaviourImpactPreviews(days, projections)
    }

    private data class ImpactHistory(
        val snapshot: com.noop.core.CoreReaderSnapshot,
        val startDate: LocalDate,
        val anchor: LocalDate,
        val answers: List<JournalBehaviorRow>,
        val excluded: Set<LocalDate>,
    )

    private fun ImpactHistory.validate(generation: Long) {
        if (CoreRuntime.readerScopeSnapshot() != snapshot) throw BridgeFailure(CoreStoreError.Stale)
        validateHostGeneration(generation)
    }

    // Both screens evaluate the same behaviour × outcome × interval family. A single
    // selected series would change the engine's multiple-comparison correction.
    private suspend fun ImpactHistory.evaluate(requiredOutcome: String? = null): ImpactFamily {
        val outcomes = buildMap<String, Map<LocalDate, Double>> {
            for ((_, wire) in BehaviourImpactRequest.outcomes) {
                when (val result = bridgeCall { this@evaluate.readOutcome(wire) }) {
                    is Result.Ok -> put(wire, result.value.mapKeys { LocalDate.parse(it.key) })
                    is Result.Err -> if (wire == requiredOutcome || result.error == CoreStoreError.Stale) {
                        throw BridgeFailure(result.error)
                    }
                }
            }
        }
        return ImpactFamily(outcomes, answers, excluded)
    }

    private fun impactHistory(generation: Long, sessionId: String, day: String, zoneID: String): ImpactHistory {
        val anchor = parseIsoDayOrInvalid(day)
        parseZoneOrInvalid(zoneID)
        validateHostGeneration(generation)
        // The in-memory sample has no native history. The isolated Sample process has its own journal path.
        if (sessionId == "sample") throw BridgeFailure(CoreStoreError.Unavailable)
        if (!isRuntimeAvailable() || !isRuntimeRunning()) {
            throw BridgeFailure(CoreStoreError.Unavailable)
        }

        val startSnap = CoreRuntime.readerScopeSnapshot()
        val startDate = anchor.minusDays(BehaviourImpactRequest.HISTORY_DAYS - 1L)
        val fromIso = startDate.toString()
        val toIso = anchor.toString()

        // Exclusions MUST succeed; failed read is an explicit error, never empty exclusions.
        val leftOutRaw = invokeRuntimeCall(
            "read.daysLeftOut",
            JSONObject().put("from", fromIso).put("to", toIso).toString(),
        ) ?: throw BridgeFailure(CoreStoreError.Storage)
        val leftOutDays = parseDaysLeftOut(leftOutRaw).mapTo(mutableSetOf()) { LocalDate.parse(it) }

        val journalRaw = invokeRuntimeCall(
            "journal.impactDays",
            JSONObject().put("from", fromIso).put("to", toIso).toString(),
        ) ?: throw BridgeFailure(CoreStoreError.Storage)
        val entries = parseJournalDayRows(journalRaw, startDate, anchor)
            .filterNot { isDailyNoteKey(it.question) }
            .map { JournalBehaviorRow(LocalDate.parse(it.day), normalizeKey(it.question), it.effectiveYes, it.question) }
        return ImpactHistory(startSnap, startDate, anchor, entries, leftOutDays)
    }

    private suspend fun ImpactHistory.readOutcome(outcome: String): Map<String, Double> {
        val metricKey = resolveCoreMetricKey(outcome)
        val activeDevice = snapshot.scope.activeDeviceId.takeIf { it.isNotBlank() } ?: "noop-strap"
        val seriesFromPort: Map<String, Double>? = if (CoreRuntime.running) {
            when (
                val seriesReply = StorePort.metricSeries(
                    MetricSeriesRequest(
                        deviceId = DeviceId(activeDevice),
                        key = MetricKey(metricKey),
                        from = LogicalDay(startDate),
                        to = LogicalDay(anchor),
                    ),
                )
            ) {
                is Result.Ok -> seriesReply.value.value.associate { it.day to it.value }.takeIf { it.isNotEmpty() }
                is Result.Err -> null
            }
        } else {
            null
        }
        return seriesFromPort ?: run {
            val fallbackRaw = invokeReadSeries(metricKey, startDate.toString(), anchor.toString())
                ?: throw BridgeFailure(CoreStoreError.Storage)
            parseSeriesPoints(fallbackRaw, startDate, anchor)
        }
    }

    public fun computeImpactProjectionPure(
        request: BehaviourImpactRequest,
        source: String?,
        entries: List<Triple<String, String, Boolean>>,
        outcomeByDay: Map<String, Double>,
        excludedDays: Set<String>,
    ): BehaviourImpactProjection {
        val anchor = LocalDate.parse(request.dayISO)
        val window = anchor.minusDays(BehaviourImpactRequest.HISTORY_DAYS - 1L)..anchor
        val answers = entries.mapNotNull { (iso, question, yes) ->
            val date = runCatching { LocalDate.parse(iso) }.getOrNull() ?: return@mapNotNull null
            if (date !in window || isDailyNoteKey(question)) return@mapNotNull null
            JournalBehaviorRow(date, normalizeKey(question), yes, question)
        }
        val series = outcomeByDay.mapKeys { LocalDate.parse(it.key) }.filterKeys { it in window }
        return ImpactFamily(mapOf(request.outcome to series), answers, excludedDays.map { LocalDate.parse(it) }.toSet())
            .project(request, source)
    }

    private class ImpactFamily(
        val outcomes: Map<String, Map<LocalDate, Double>>,
        private val answers: List<JournalBehaviorRow>,
        private val excluded: Set<LocalDate>,
    ) {
        private val rows = JournalImpactEngine.evaluate(outcomes, answers, excluded, followingNightOnly = true)
            .associateBy { it.canonical to it.outcome }

        fun project(request: BehaviourImpactRequest, source: String?): BehaviourImpactProjection {
            val canonical = normalizeKey(request.questionId)
            val row = rows[canonical to request.outcome]
            val lag = BehaviourImpactRequest.FOLLOWING_NIGHT
            // Even with no eligible pairs, disclose exclusions for this same wake interval.
            val omitted = row?.feverDaysExcluded ?: if (excluded.isEmpty()) 0 else {
                JournalImpactEngine.extractObservations(
                    outcomes.getValue(request.outcome), answers, canonical, request.outcome, lag, excluded,
                ).feverExcludedDates.size
            }
            val ranked = row?.effectDelta != null
            return BehaviourImpactProjection(
                generation = request.generation,
                sourceRevision = request.sourceRevision,
                dayISO = request.dayISO,
                zoneID = request.zoneID,
                source = source,
                missingReasons = emptyList(),
                questionId = request.questionId,
                exposed = row?.nYes ?: 0,
                comparison = row?.nNo ?: 0,
                effect = row?.effectDelta,
                confidence = if (ranked) 0.95 else null,
                excluded = omitted,
                adjustedP = row?.adjustedP,
                lower = row?.ciLow,
                upper = row?.ciHigh,
                disclosure = when {
                    !ranked -> "building"
                    row?.fdrSignificant == true -> "verified"
                    else -> "no_clear_difference"
                },
                trialEligible = ranked && resolveCoreMetricKey(request.outcome) != "sleepMinutes",
                lagDays = lag,
                outcome = request.outcome,
            )
        }
    }

    public suspend fun trials(
        request: TrialsRequest,
    ): Result<TrialsProjection, CoreStoreError> = bridgeCall {
        val day = parseIsoDayOrInvalid(request.dayISO)
        val zone = parseZoneOrInvalid(request.zoneID)
        val requestedTrialId = request.trialId
        validateHostGeneration(request.generation)
        if (!isRuntimeAvailable()) {
            throw BridgeFailure(CoreStoreError.Unavailable)
        }

        val dbPath = resolveBiohackDbPath(request.sessionId)
            ?: throw BridgeFailure(CoreStoreError.Unavailable)
        val weekZone = WeekZone.of(zone, day)
        val ticketGen = request.generation
        val trialsReply = callBiohackJson(
            dbPath = dbPath,
            generation = ticketGen,
            nowSec = request.nowSec,
            zone = weekZone,
            op = "biohack.trialRead",
            writing = false,
        ) {
            put("op", "listTrials")
        }
        val evidenceReply = callBiohackJson(
            dbPath = dbPath,
            generation = ticketGen,
            nowSec = request.nowSec,
            zone = weekZone,
            op = "biohack.trialRead",
            writing = false,
        ) {
            put("op", "listEvidence")
        }
        val metabolicReply = callBiohackJson(
            dbPath = dbPath,
            generation = ticketGen,
            nowSec = request.nowSec,
            zone = weekZone,
            op = "biohack.metabolicRead",
            writing = false,
        ) {
            put("op", "metabolicLog")
            put("date", day.toString())
        }
        val revReply = callBiohackJson(
            dbPath = dbPath,
            generation = ticketGen,
            nowSec = request.nowSec,
            zone = weekZone,
            op = "biohack.journalRevision",
            writing = false,
        )
        validateHostGeneration(request.generation)

        val revision = revReply.journalRevision()
        for (reply in listOf(trialsReply, evidenceReply, metabolicReply)) {
            if (reply.journalRevision() != revision) throw BridgeFailure(CoreStoreError.Stale)
        }
        val payloads = trialsReply.getJSONArray("payloadsJson")
        val evidencePayloads = evidenceReply.getJSONArray("payloadsJson")
        val trialIds = ArrayList<String>(payloads.length() + evidencePayloads.length())
        val phases = ArrayList<String>(payloads.length() + evidencePayloads.length())
        val protocolIds = ArrayList<String>(payloads.length() + evidencePayloads.length())
        val seenTrialIds = HashSet<String>()
        val outcomes = mutableMapOf<String, TrialOutcome>()
        var progress: TrialPhaseProgress? = null
        var primaryMetric: String? = null
        val missing = ArrayList<String>()
        var eligibleDays = 0
        var activeDelta: Double? = null
        var activeLower: Double? = null
        var activeUpper: Double? = null
        val observations = ArrayList<Double?>()
        val dayKeys = ArrayList<String>()

        for (i in 0 until payloads.length()) {
            val obj = JSONObject(payloads.getString(i))
            val protocol = obj.getJSONObject("protocol")
            val tid = protocol.getString("trialId")
            if (requestedTrialId != null && requestedTrialId != tid) continue
            val state = obj.getString("state")
            val compound = protocol.optString("compound", tid)
            val doseMg = protocol.optDouble("doseMg", 0.0)
            val headline = if (doseMg > 0.0) "$compound \u00B7 ${formatExactDoseAmount(doseMg)} mg" else compound
            if (seenTrialIds.add(tid)) {
                trialIds.add(tid)
                phases.add(state)
                protocolIds.add(headline)
            }
            if (state in ACTIVE_TRIAL_PHASES) {
                if (progress == null) {
                    progress = phaseProgress(obj, day)
                    if (progress != null) primaryMetric = protocol.getString("primaryMetric")
                }
                val baseObs = obj.optJSONArray("baselineObservations") ?: JSONArray()
                val activeObs = obj.optJSONArray("activeObservations") ?: JSONArray()
                val washObs = obj.optJSONArray("washoutObservations") ?: JSONArray()
                eligibleDays = baseObs.length() + activeObs.length()
                val allPhaseObs = listOf(baseObs, activeObs, washObs)
                for (arr in allPhaseObs) {
                    for (j in 0 until arr.length()) {
                        val o = arr.getJSONObject(j)
                        if (tid == progress?.trialId && o.optString("date") == day.toString()) {
                            if (arr === washObs && o.opt("doseTaken") == true) missing.add("washout_dose_taken")
                            if ((arr === baseObs && state != "BASELINE_GATE") || (arr === activeObs && state != "ACTIVE_STACK")) {
                                missing.add("night_in_other_phase")
                            }
                        }
                        dayKeys.add(o.optString("date", ""))
                        val metricVal = when {
                            o.has("metricValue") && !o.isNull("metricValue") -> o.getDouble("metricValue")
                            o.has("primaryMetricValue") && !o.isNull("primaryMetricValue") -> o.getDouble("primaryMetricValue")
                            else -> null
                        }
                        observations.add(metricVal)
                    }
                }
            }
            val evidenceObj = obj.optJSONObject("evidence")
            if (evidenceObj != null && evidenceObj.optString("trialId") == tid) {
                outcomes[tid] = trialOutcome(evidenceObj)
            }
            val effectObj = evidenceObj?.optJSONObject("effect") ?: obj.optJSONObject("verdict")
            if (effectObj != null && activeDelta == null) {
                if (effectObj.has("pointEstimate") && !effectObj.isNull("pointEstimate")) {
                    activeDelta = effectObj.getDouble("pointEstimate")
                }
                when {
                    effectObj.has("ciLower95") && !effectObj.isNull("ciLower95") -> activeLower = effectObj.getDouble("ciLower95")
                    effectObj.has("ciLow") && !effectObj.isNull("ciLow") -> activeLower = effectObj.getDouble("ciLow")
                }
                when {
                    effectObj.has("ciUpper95") && !effectObj.isNull("ciUpper95") -> activeUpper = effectObj.getDouble("ciUpper95")
                    effectObj.has("ciHigh") && !effectObj.isNull("ciHigh") -> activeUpper = effectObj.getDouble("ciHigh")
                }
            }
        }

        for (i in 0 until evidencePayloads.length()) {
            val ev = JSONObject(evidencePayloads.getString(i))
            val tid = ev.getString("trialId")
            if (requestedTrialId != null && requestedTrialId != tid) continue
            val compound = ev.optString("compound", tid)
            val doseMg = ev.optDouble("doseMg", 0.0)
            val headline = if (doseMg > 0.0) "$compound \u00B7 ${formatExactDoseAmount(doseMg)} mg" else compound
            val verdictState = ev.optString("verdict", "INCONCLUSIVE")
            outcomes.putIfAbsent(tid, trialOutcome(ev))
            if (seenTrialIds.add(tid)) {
                trialIds.add(tid)
                phases.add(verdictState)
                protocolIds.add(headline)
            }
            val effectObj = ev.optJSONObject("effect")
            if (effectObj != null && activeDelta == null) {
                if (effectObj.has("pointEstimate") && !effectObj.isNull("pointEstimate")) {
                    activeDelta = effectObj.getDouble("pointEstimate")
                }
                if (effectObj.has("ciLower95") && !effectObj.isNull("ciLower95")) {
                    activeLower = effectObj.getDouble("ciLower95")
                }
                if (effectObj.has("ciUpper95") && !effectObj.isNull("ciUpper95")) {
                    activeUpper = effectObj.getDouble("ciUpper95")
                }
            }
        }

        val confounders = ArrayList<String>()
        val logRaw = metabolicReply.optString("payloadJson", "").takeIf { it.isNotBlank() && it != "null" }
        if (logRaw != null) {
            val logObj = JSONObject(logRaw)
            val arr = logObj.optJSONArray("confounders") ?: JSONArray()
            for (i in 0 until arr.length()) {
                confounders.add(arr.getString(i))
            }
        }

        val followingNight = primaryMetric?.let {
            try {
                readNextNightPrimaryMetricOrThrow(day, it)
            } catch (failure: BridgeFailure) {
                if (failure.error != CoreStoreError.Unavailable) throw failure
                missing.add("night_unmeasured")
                null
            }
        }

        TrialsProjection(
            generation = resolveActiveGeneration(request.generation),
            sourceRevision = revision,
            dayISO = day.toString(),
            zoneID = zone.id,
            source = request.sessionId.ifBlank { "live" },
            missingReasons = missing,
            trialIds = trialIds,
            eligibleDays = eligibleDays,
            delta = activeDelta,
            phases = phases,
            protocolIds = protocolIds,
            dayKeys = dayKeys,
            confounders = confounders,
            observations = observations,
            lower = activeLower,
            upper = activeUpper,
            phaseProgress = progress,
            followingNight = followingNight,
            outcomes = outcomes,
        )
    }

    public suspend fun applyCheckIn(
        command: CheckInChange,
    ): Result<CheckInReceipt, CoreStoreError> = bridgeCall {
        val day = parseIsoDayOrInvalid(command.dayISO)
        val zone = parseZoneOrInvalid(command.zoneID)
        if (command.operationId.isBlank()) throw BridgeFailure(CoreStoreError.Invalid)
        if (command.sessionId == "sample") throw BridgeFailure(CoreStoreError.Refused)
        validateHostGeneration(command.generation)
        if (!isRuntimeAvailable()) throw BridgeFailure(CoreStoreError.Unavailable)

        val snap = CoreRuntime.readerScopeSnapshot()
        val beforeRevision = snap.revision
        if (command.expectedRevision != beforeRevision) {
            throw BridgeFailure(CoreStoreError.Stale)
        }

        val committed = ArrayList<String>()
        val unapplied = ArrayList<String>()
        var lastUndoToken: String? = null
        val mode = command.draftId.trim()

        when {
            // 1. Custom check-in behaviour creation (`custom:bool`, `custom:numeric`, `custom:numeric:<unit>`)
            mode == "custom:bool" || mode == "custom:toggle" || mode == "custom:numeric" || mode.startsWith("custom:numeric:") -> {
                val rawPrompt = command.canonicalIds.singleOrNull()?.trim().orEmpty()
                if (rawPrompt.isEmpty() || isDailyNoteKey(rawPrompt) || '|' in rawPrompt) {
                    throw BridgeFailure(CoreStoreError.Invalid)
                }
                val isNumeric = mode == "custom:numeric" || mode.startsWith("custom:numeric:")
                val unit = if (mode.startsWith("custom:numeric:")) {
                    mode.removePrefix("custom:numeric:").trim().ifEmpty { null }
                } else {
                    null
                }
                val hostWriter = hostCustomBehaviourWriter
                if (hostWriter != null) {
                    if (!hostWriter(command.sessionId, rawPrompt, isNumeric, unit)) {
                        throw BridgeFailure(CoreStoreError.Storage)
                    }
                } else {
                    val dbPath = resolveBiohackDbPath(command.sessionId)
                        ?: throw BridgeFailure(CoreStoreError.Unavailable)
                    val nowSec = Instant.now().epochSecond
                    val weekZone = WeekZone.of(zone, day)
                    val ticketGen = command.generation
                    val existingReply = callBiohackJson(
                        dbPath = dbPath,
                        generation = ticketGen,
                        nowSec = nowSec,
                        zone = weekZone,
                        op = "biohack.behaviourRead",
                        writing = false,
                    ) {
                        put("activeOnly", false)
                    }
                    // Keep identity compatible with CustomBehaviourRecord.idFor in :app.
                    val customId = "custom." + normalizeWordKey(rawPrompt).replace(' ', '_').ifEmpty { "behaviour" }
                    val existingPayloads = existingReply.getJSONArray("payloadsJson")
                    val items = JSONArray()
                    var maxSort = -1
                    for (i in 0 until existingPayloads.length()) {
                        val obj = JSONObject(existingPayloads.getString(i))
                        if (obj.getString("id") == customId || normalizeKey(obj.getString("prompt")) == normalizeKey(rawPrompt)) {
                            throw BridgeFailure(CoreStoreError.Invalid)
                        }
                        maxSort = maxOf(maxSort, obj.optInt("sortIndex", i))
                        items.put(obj)
                    }
                    items.put(
                        buildCustomBehaviourWireItem(
                            id = customId,
                            prompt = rawPrompt,
                            isNumeric = isNumeric,
                            unit = unit,
                            createdAtSec = nowSec,
                            updatedAtSec = nowSec,
                            sortIndex = maxSort + 1,
                        ),
                    )
                    if (CoreRuntime.readerScopeSnapshot() != snap) throw BridgeFailure(CoreStoreError.Stale)
                    val saved = callBiohackJson(
                        dbPath = dbPath,
                        generation = ticketGen,
                        nowSec = nowSec,
                        zone = weekZone,
                        op = "biohack.replaceCustomBehaviours",
                        writing = true,
                    ) {
                        put("items", items)
                    }
                    if (saved.optInt("count", -1) != items.length()) throw BridgeFailure(CoreStoreError.UnknownCommit)
                }
                committed.add(rawPrompt)
            }

            // 2. Apply recurring defaults via conditional `journal.insertIfAbsent`
            mode == "apply_defaults" || mode == "apply_defaults:true" || mode == "apply_defaults:false" -> {
                if (!isRuntimeRunning()) throw BridgeFailure(CoreStoreError.Unavailable)
                val defaultMap = hostRecurringDefaultsProvider?.invoke(command.sessionId).orEmpty()
                val catalogJson = hostCatalogJsonProvider?.invoke(command.sessionId)
                val activeOwner = snap.scope.activeDeviceId.takeIf { it.isNotBlank() }
                val pairs = ArrayList<Pair<String, Boolean>>()
                if (command.canonicalIds.isNotEmpty()) {
                    for (spec in command.canonicalIds) {
                        when {
                            spec.endsWith("=true") -> {
                                val q = spec.removeSuffix("=true").trim()
                                if (q.isEmpty() || isDailyNoteKey(q)) throw BridgeFailure(CoreStoreError.Invalid)
                                pairs.add(q to true)
                            }
                            spec.endsWith("=false") -> {
                                val q = spec.removeSuffix("=false").trim()
                                if (q.isEmpty() || isDailyNoteKey(q)) throw BridgeFailure(CoreStoreError.Invalid)
                                pairs.add(q to false)
                            }
                            else -> {
                                val q = spec.trim()
                                if (q.isEmpty() || isDailyNoteKey(q) || '=' in q) throw BridgeFailure(CoreStoreError.Invalid)
                                val lookup = defaultMap[normalizeKey(q)]
                                    ?: when (mode.removePrefix("apply_defaults:")) {
                                        "false" -> false
                                        "true", "apply_defaults" -> true
                                        else -> throw BridgeFailure(CoreStoreError.Invalid)
                                    }
                                pairs.add(q to lookup)
                            }
                        }
                    }
                } else {
                    for ((question, answerYes) in defaultMap) {
                        val clean = question.trim()
                        if (clean.isNotEmpty() && !isDailyNoteKey(clean)) {
                            pairs.add(clean to answerYes)
                        }
                    }
                }
                if (pairs.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
                for ((question, answerYes) in pairs) {
                    val args = JSONObject()
                        .put("source", JOURNAL_NATIVE_SOURCE)
                        .put("day", command.dayISO)
                        .put("question", question)
                        .put("answeredYes", answerYes)
                    if (activeOwner != null) args.put("expectedOwner", activeOwner)
                    if (!catalogJson.isNullOrBlank()) args.put("journalCatalog", catalogJson)
                    validateHostGeneration(command.generation)
                    val raw = invokeRuntimeCall("journal.insertIfAbsent", args.toString())
                        ?: throw BridgeFailure(CoreStoreError.UnknownCommit)
                    val reply = JSONObject(raw)
                    if (reply.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(reply.optString("error")))
                    if (reply.opt("inserted") !is Boolean) throw BridgeFailure(CoreStoreError.Decode)
                    if (reply.getBoolean("inserted")) {
                        committed.add(question)
                    } else {
                        unapplied.add(question)
                    }
                }
            }

            // Never delete another field kind or interpret an arbitrary entity as the daily note.
            mode == "clear:bool" || mode == "clear:numeric" || mode == "clear:note" -> {
                if (!isRuntimeRunning()) throw BridgeFailure(CoreStoreError.Unavailable)
                val targets = if (mode == "clear:note") {
                    if (command.canonicalIds.any { it != "daily_note" && !isDailyNoteKey(it) }) {
                        throw BridgeFailure(CoreStoreError.Invalid)
                    }
                    listOf(DAILY_NOTE_CANONICAL)
                } else {
                    command.canonicalIds.map { it.trim() }
                }
                if (targets.isEmpty() || targets.any { it.isEmpty() || (mode != "clear:note" && isDailyNoteKey(it)) }) {
                    throw BridgeFailure(CoreStoreError.Invalid)
                }
                val dayRaw = invokeRuntimeCall(
                    "journal.day",
                    JSONObject().put("from", day.toString()).put("to", day.toString()).toString(),
                ) ?: throw BridgeFailure(CoreStoreError.Storage)
                val existingDayRows = parseJournalDayRows(dayRaw, day, day).associateBy { normalizeKey(it.question) }
                if (CoreRuntime.readerScopeSnapshot() != snap) throw BridgeFailure(CoreStoreError.Stale)
                for (question in targets) {
                    val existing = existingDayRows[normalizeKey(question)]
                    val canClear = when (mode) {
                        "clear:bool" -> existing?.numericValue == null && existing?.notes.isNullOrBlank()
                        "clear:numeric" -> existing?.numericValue != null && existing.notes.isNullOrBlank()
                        else -> true
                    }
                    if (existing == null || !canClear) {
                        unapplied.add(question)
                        continue
                    }
                    val deleteQuestion = existing.question
                    validateHostGeneration(command.generation)
                    val raw = invokeRuntimeCall(
                        "input.journalDelete",
                        JSONObject()
                            .put("source", JOURNAL_NATIVE_SOURCE)
                            .put("day", command.dayISO)
                            .put("question", deleteQuestion)
                            .toString(),
                    ) ?: throw BridgeFailure(CoreStoreError.UnknownCommit)
                    val reply = JSONObject(raw)
                    if (reply.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(reply.optString("error")))
                    if (reply.opt("ok") != true) throw BridgeFailure(CoreStoreError.UnknownCommit)
                    lastUndoToken = reply.optString("undoId", "").takeIf { it.isNotEmpty() } ?: lastUndoToken
                    committed.add(question)
                }
            }

            // 4. Single journal write or explicit empty-note clear
            mode == "note" || mode.startsWith("note:") -> {
                if (!isRuntimeRunning()) throw BridgeFailure(CoreStoreError.Unavailable)
                val noteText = if (mode == "note") "" else mode.removePrefix("note:").trim()
                if (noteText.isEmpty()) {
                    val raw = invokeRuntimeCall(
                        "input.journalDelete",
                        JSONObject()
                            .put("source", JOURNAL_NATIVE_SOURCE)
                            .put("day", command.dayISO)
                            .put("question", DAILY_NOTE_CANONICAL)
                            .toString(),
                    ) ?: throw BridgeFailure(CoreStoreError.UnknownCommit)
                    val reply = JSONObject(raw)
                    if (reply.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(reply.optString("error")))
                    if (reply.opt("ok") != true) throw BridgeFailure(CoreStoreError.UnknownCommit)
                    lastUndoToken = reply.optString("undoId", "").takeIf { it.isNotEmpty() }
                    committed.add(DAILY_NOTE_CANONICAL)
                } else {
                    val noteRow = JSONObject()
                        .put("day", command.dayISO)
                        .put("question", DAILY_NOTE_CANONICAL)
                        .put("answeredYes", true)
                        .put("notes", noteText)
                    val raw = invokeRuntimeCall(
                        "input.journalWrite",
                        JSONObject()
                            .put("source", JOURNAL_NATIVE_SOURCE)
                            .put("rows", JSONArray().put(noteRow))
                            .put("replacesNumber", false)
                            .toString(),
                    ) ?: throw BridgeFailure(CoreStoreError.UnknownCommit)
                    val reply = JSONObject(raw)
                    if (reply.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(reply.optString("error")))
                    if (reply.opt("ok") != true) throw BridgeFailure(CoreStoreError.UnknownCommit)
                    committed.add(DAILY_NOTE_CANONICAL)
                }
            }

            // 5. Explicit numeric or boolean answer writes (rejects any unrecognized draft token)
            mode == "numeric" || mode.startsWith("numeric:") || mode == "bool:true" || mode == "bool:false" || mode == "batch" -> {
                if (!isRuntimeRunning()) throw BridgeFailure(CoreStoreError.Unavailable)
                if (command.canonicalIds.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
                val rows = JSONArray()
                for (spec in command.canonicalIds) {
                    val parsed = parseCanonicalMutationSpec(spec, command.dayISO, mode)
                    rows.put(parsed.first)
                    committed.add(parsed.second)
                }
                val replacesNumeric = mode == "numeric" || mode.startsWith("numeric:")
                val raw = invokeRuntimeCall(
                    "input.journalWrite",
                    JSONObject()
                        .put("source", JOURNAL_NATIVE_SOURCE)
                        .put("rows", rows)
                        .put("replacesNumber", replacesNumeric)
                        .toString(),
                ) ?: throw BridgeFailure(CoreStoreError.UnknownCommit)
                val reply = JSONObject(raw)
                if (reply.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(reply.optString("error")))
                if (reply.opt("ok") != true) throw BridgeFailure(CoreStoreError.UnknownCommit)
                val kept = reply.getJSONArray("kept")
                for (i in 0 until kept.length()) {
                    val keptQuestion = kept.getJSONObject(i).optString("question", "")
                    if (keptQuestion.isNotEmpty()) {
                        committed.remove(keptQuestion)
                        unapplied.add(keptQuestion)
                    }
                }
            }

            else -> throw BridgeFailure(CoreStoreError.Invalid)
        }

        if (committed.isNotEmpty()) CoreRuntime.noteDataChanged()
        val afterRevision = CoreRuntime.readerScopeSnapshot().revision
        CheckInReceipt(
            generation = resolveActiveGeneration(command.generation),
            operationId = command.operationId,
            revision = afterRevision,
            undoToken = lastUndoToken,
            committed = committed,
            unapplied = unapplied,
        )
    }

    public suspend fun applyTrial(
        command: TrialCommand,
    ): Result<TrialReceipt, CoreStoreError> = bridgeCall {
        val day = parseIsoDayOrInvalid(command.dayISO)
        val zone = parseZoneOrInvalid(command.zoneID)
        val commandTrialId = command.trialId?.trim()
        if (commandTrialId != null && commandTrialId.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
        if (command.operationId.isBlank() || command.protocolId.isBlank()) {
            throw BridgeFailure(CoreStoreError.Invalid)
        }
        if (command.sessionId == "sample") {
            throw BridgeFailure(CoreStoreError.Refused)
        }
        validateHostGeneration(command.generation)
        if (!isRuntimeAvailable()) {
            throw BridgeFailure(CoreStoreError.Unavailable)
        }

        val dbPath = resolveBiohackDbPath(command.sessionId)
            ?: throw BridgeFailure(CoreStoreError.Unavailable)
        val nowSec = Instant.now().epochSecond
        val weekZone = WeekZone.of(zone, day)
        val ticketGen = command.generation

        val beforeRev = callBiohackJson(
            dbPath = dbPath,
            generation = ticketGen,
            nowSec = nowSec,
            zone = weekZone,
            op = "biohack.journalRevision",
            writing = false,
        ).journalRevision()

        if (beforeRev != command.expectedRevision) {
            throw BridgeFailure(CoreStoreError.Stale)
        }

        val draft = command.draftId.trim()
        if (draft.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)

        val (effectiveTrialId, afterRev) = executeTrialMutation(
            dbPath = dbPath,
            ticketGen = ticketGen,
            nowSec = nowSec,
            day = day,
            zone = weekZone,
            commandTrialId = commandTrialId,
            protocolId = command.protocolId.trim(),
            draft = draft,
            expectedRevision = beforeRev,
        )

        TrialReceipt(
            generation = resolveActiveGeneration(command.generation),
            operationId = command.operationId,
            revision = afterRev,
            undoToken = null,
            trialId = effectiveTrialId,
        )
    }

    // -------------------------------------------------------------------------
    // Internal generation, wire & statistical helpers
    // -------------------------------------------------------------------------

    private val ACTIVE_TRIAL_PHASES: Set<String> = setOf(
        "HYPOTHESIS",
        "BASELINE_GATE",
        "ACTIVE_STACK",
        "WASHOUT",
        "VERDICT_AUDIT",
    )

    private val VALID_PRIMARY_METRICS: Set<String> = setOf(
        "HRV_MS",
        "RHR_BPM",
        "DEEP_SLEEP_MIN",
        "RECOVERY_PCT",
    )

    private val VALID_CONFOUNDER_TYPES: Set<String> = setOf(
        "FEVER",
        "ALCOHOL",
        "EXTREME_STRAIN",
        "LATE_MEAL",
        "TRAVEL",
        "ILLNESS",
    )

    private class BridgeFailure(val error: CoreStoreError) : RuntimeException()

    private fun isRuntimeAvailable(): Boolean =
        runtimeAvailableOverride?.invoke() ?: CoreRuntime.available

    private fun isRuntimeRunning(): Boolean =
        runtimeAvailableOverride?.invoke() ?: CoreRuntime.running

    private fun invokeRuntimeCall(op: String, argsJson: String): String? {
        val override = runtimeCallOverride
        return if (override != null) override.invoke(op, argsJson) else CoreRuntime.call(op, argsJson)
    }

    private fun invokeReadSeries(metricKey: String, fromIso: String, toIso: String): String? {
        val override = runtimeCallOverride
        if (override != null) {
            return override.invoke(
                "read.series",
                JSONObject().put("metric", metricKey).put("from", fromIso).put("to", toIso).toString(),
            )
        }
        return CoreRuntime.readSeries(metricKey, fromIso, toIso)
    }

    private fun JSONObject.journalRevision(): Long {
        val revision = opt("journalRevision")
        if (revision !is Long && revision !is Int) throw BridgeFailure(CoreStoreError.Decode)
        return (revision as Number).toLong().takeIf { it >= 0L } ?: throw BridgeFailure(CoreStoreError.Decode)
    }

    private fun validateHostGeneration(requestedGeneration: Long) {
        if (requestedGeneration < 0L) throw BridgeFailure(CoreStoreError.Invalid)
        val current = hostGenerationProvider?.invoke() ?: return
        if (current != requestedGeneration) throw BridgeFailure(CoreStoreError.Stale)
    }

    private fun resolveActiveGeneration(requestedGeneration: Long): Long {
        validateHostGeneration(requestedGeneration)
        return requestedGeneration
    }

    private suspend fun <T> bridgeCall(
        block: suspend () -> T,
    ): Result<T, CoreStoreError> = withContext(Dispatchers.IO) {
        try {
            Result.Ok(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BridgeFailure) {
            Result.Err(failure.error)
        } catch (_: JSONException) {
            Result.Err(CoreStoreError.Decode)
        } catch (_: IllegalArgumentException) {
            Result.Err(CoreStoreError.Invalid)
        } catch (stateErr: IllegalStateException) {
            val msg = stateErr.message.orEmpty()
            val mapped = when {
                msg.contains("stale storeGeneration", ignoreCase = true) -> CoreStoreError.Stale
                msg.contains("refused:", ignoreCase = true) -> CoreStoreError.Refused
                else -> CoreStoreError.Storage
            }
            Result.Err(mapped)
        } catch (_: UnsatisfiedLinkError) {
            Result.Err(CoreStoreError.Unavailable)
        } catch (_: Throwable) {
            Result.Err(CoreStoreError.Storage)
        }
    }

    private fun parseIsoDayOrInvalid(dayIso: String): LocalDate =
        runCatching { LocalDate.parse(dayIso.trim()) }.getOrElse {
            throw BridgeFailure(CoreStoreError.Invalid)
        }

    private fun parseZoneOrInvalid(zoneId: String): ZoneId =
        runCatching { ZoneId.of(zoneId.trim()) }.getOrElse {
            throw BridgeFailure(CoreStoreError.Invalid)
        }

    private fun resolveBiohackDbPath(sessionId: String): String? {
        val candidate = sessionId.trim()
        if (candidate.endsWith(".sqlite") || candidate.endsWith(".db") || candidate.contains('/') || candidate.contains('\\')) {
            return candidate
        }
        return hostJournalPathProvider?.invoke(candidate)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun callBiohackJson(
        dbPath: String,
        generation: Long,
        nowSec: Long,
        zone: WeekZone,
        op: String,
        writing: Boolean,
        encode: JSONObject.() -> Unit = {},
    ): JSONObject {
        validateHostGeneration(generation)
        val clock = JSONObject().put("offsetSec", zone.offsetSec)
        if (zone.transitions.isNotEmpty()) {
            val arr = JSONArray()
            for (tr in zone.transitions) {
                arr.put(JSONObject().put("epochSec", tr.epochSec).put("offsetSec", tr.offsetSec))
            }
            clock.put("transitions", arr)
        }
        val args = JSONObject()
            .put("dbPath", dbPath)
            .put("nowEpochSec", nowSec)
            .put("zone", clock)
            .apply(encode)
        val mode = if (writing) {
            CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE
        } else {
            CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ
        }
        val ticket = CoreRuntime.BiohackAdmission.Ticket(
            dbPath = dbPath,
            openMode = mode,
            operationId = UUID.randomUUID().toString(),
            expectedGeneration = generation,
        )
        val override = runtimeCallOverride
        val payload = args.toString()
        val context = currentCoroutineContext()
        context.ensureActive()
        val raw = if (override != null) {
            CoreRuntime.BiohackAdmission.validate(op, ticket)
            override.invoke(op, payload)
        } else {
            val gate = journalGate ?: throw BridgeFailure(CoreStoreError.Unavailable)
            gate {
                // Cancellation or restore may have occurred while this thread waited for the file.
                context.ensureActive()
                CoreRuntime.callAdmitted(op, payload, ticket)
            }
        } ?: throw BridgeFailure(
            when {
                CoreRuntime.refusedByStoreLatch(op) -> CoreStoreError.Refused
                writing -> CoreStoreError.UnknownCommit
                else -> CoreStoreError.Unavailable
            },
        )
        val reply = JSONObject(raw)
        if (reply.has("error")) {
            throw BridgeFailure(CoreStoreError.fromWireCode(reply.optString("error")))
        }
        if (writing && op != "biohack.replaceCustomBehaviours" && reply.opt("ok") != true) {
            throw BridgeFailure(CoreStoreError.UnknownCommit)
        }
        return reply
    }

    private fun buildCustomBehaviourWireItem(
        id: String,
        prompt: String,
        isNumeric: Boolean,
        unit: String?,
        createdAtSec: Long,
        updatedAtSec: Long,
        sortIndex: Int,
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", prompt)
        put("prompt", prompt)
        put("answerKind", if (isNumeric) "COUNT" else "TOGGLE")
        put("active", true)
        put("createdAtEpochSec", createdAtSec)
        put("updatedAtEpochSec", updatedAtSec)
        put("group", "Other")
        if (!unit.isNullOrBlank()) put("unit", unit)
        put("sortIndex", sortIndex)
        put("aliases", JSONArray())
    }

    private suspend fun executeTrialMutation(
        dbPath: String,
        ticketGen: Long,
        nowSec: Long,
        day: LocalDate,
        zone: WeekZone,
        commandTrialId: String?,
        protocolId: String,
        draft: String,
        expectedRevision: Long,
    ): Pair<String, Long> {
        // Only accept explicit actions. A client-provided JSON record could bypass the
        // frozen protocol, identity and supersession checks below.
        suspend fun read(op: String, encode: JSONObject.() -> Unit): JSONObject {
            val reply = callBiohackJson(dbPath, ticketGen, nowSec, zone, op, writing = false, encode = encode)
            if (reply.journalRevision() != expectedRevision) throw BridgeFailure(CoreStoreError.Stale)
            return reply
        }

        suspend fun commit(record: JSONObject, activate: Boolean = false, replacing: String? = null): Pair<String, Long> {
            val reply = callBiohackJson(dbPath, ticketGen, nowSec, zone, "biohack.trialWrite", writing = true) {
                put("op", if (activate) "activateTrial" else "updateTrial")
                put("expectedRevision", expectedRevision)
                if (replacing != null) put("expectedActiveTrialId", replacing)
                put("payloadJson", record.toString())
            }
            if (reply.opt("changed") != true) throw BridgeFailure(CoreStoreError.UnknownCommit)
            return record.getJSONObject("protocol").getString("trialId") to reply.journalRevision()
        }

        // Day-stack actions update only the selected field on the existing metabolic log.
        if (draft.startsWith("toggle_confounder:") || draft.startsWith("trial_note:")) {
            val metabolicReply = read("biohack.metabolicRead") {
                put("op", "metabolicLog")
                put("date", day.toString())
            }
            val existingPayload = metabolicReply.get("payloadJson").let { payload ->
                when (payload) {
                    JSONObject.NULL -> null
                    is String -> payload
                    else -> throw BridgeFailure(CoreStoreError.Decode)
                }
            }
            val logObj = if (existingPayload != null) {
                JSONObject(existingPayload)
            } else {
                JSONObject()
                    .put("date", day.toString())
                    .put("alcoholUnits", 0.0)
                    .put("electrolytesMg", 0.0)
                    .put("confounders", JSONArray())
            }
            if (logObj.opt("date") != day.toString()) throw BridgeFailure(CoreStoreError.Decode)
            if (draft.startsWith("toggle_confounder:")) {
                val code = draft.removePrefix("toggle_confounder:").trim().uppercase(Locale.US)
                if (code !in VALID_CONFOUNDER_TYPES) throw BridgeFailure(CoreStoreError.Invalid)
                val current = LinkedHashSet<String>()
                val arr = logObj.getJSONArray("confounders")
                for (i in 0 until arr.length()) current.add(arr.getString(i))
                if (!current.remove(code)) current.add(code)
                logObj.put("confounders", JSONArray(current.toList()))
            } else {
                val note = draft.removePrefix("trial_note:").trim()
                if (note.isEmpty()) logObj.remove("notes") else logObj.put("notes", note)
            }
            val saved = callBiohackJson(dbPath, ticketGen, nowSec, zone, "biohack.metabolicWrite", writing = true) {
                put("payloadJson", logObj.toString())
            }
            return (commandTrialId ?: protocolId) to saved.journalRevision()
        }

        // Load existing trials & evidence for structured trial lifecycle mutations
        val trialsReply = read("biohack.trialRead") {
            put("op", "listTrials")
        }
        val evidenceReply = read("biohack.trialRead") {
            put("op", "listEvidence")
        }
        val existingTrials = parseJsonPayloadObjects(trialsReply.getJSONArray("payloadsJson"))
        val existingEvidence = parseJsonPayloadObjects(evidenceReply.getJSONArray("payloadsJson"))
        val nextNumber = computeNextTrialNumber(existingTrials, existingEvidence)

        // Freeze / Create / Supersede a trial protocol (`freeze:...`, `create:...`, `supersede:...`)
        if (draft.startsWith("freeze:") || draft.startsWith("create:") || draft.startsWith("supersede:")) {
            val body = draft.substringAfter(':').trim()
            val parts = body.split('|')
            val compound = parts.firstOrNull()?.trim().orEmpty()
            if (compound.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)

            var doseMg = 0.0
            var baselineDays = 14
            var activeDays = 14
            var washoutDays = 7
            var metric = "HRV_MS"
            var explicitDirection: String? = null
            var supersedeExpectedId: String? = null
            var timingRule = "Daily"
            var notes = ""

            val fields = mutableSetOf<String>()
            for (seg in parts.drop(1)) {
                val key = seg.substringBefore('=', "").trim().lowercase(Locale.US)
                val value = seg.substringAfter('=', "").trim()
                if (!fields.add(key) || value.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
                when (key) {
                    "dose" -> {
                        val parsed = value.toDoubleOrNull()
                        if (parsed == null || !parsed.isFinite() || parsed < 0.0) throw BridgeFailure(CoreStoreError.Invalid)
                        doseMg = parsed
                    }
                    "baseline" -> {
                        val parsed = value.toIntOrNull()
                        if (parsed == null || parsed < 3) throw BridgeFailure(CoreStoreError.Invalid)
                        baselineDays = parsed
                    }
                    "active" -> {
                        val parsed = value.toIntOrNull()
                        if (parsed == null || parsed < 3) throw BridgeFailure(CoreStoreError.Invalid)
                        activeDays = parsed
                    }
                    "washout" -> {
                        val parsed = value.toIntOrNull()
                        if (parsed == null || parsed < 0) throw BridgeFailure(CoreStoreError.Invalid)
                        washoutDays = parsed
                    }
                    "metric" -> {
                        if (value !in VALID_PRIMARY_METRICS) throw BridgeFailure(CoreStoreError.Invalid)
                        metric = value
                    }
                    "direction" -> {
                        val upper = value.uppercase(Locale.US)
                        if (upper != "INCREASE" && upper != "DECREASE") throw BridgeFailure(CoreStoreError.Invalid)
                        explicitDirection = upper
                    }
                    "supersede" -> supersedeExpectedId = value
                    "timing" -> timingRule = value
                    "notes" -> notes = value
                    else -> throw BridgeFailure(CoreStoreError.Invalid)
                }
            }

            if (draft.startsWith("freeze:") && !fields.containsAll(listOf("dose", "active", "washout", "metric"))) {
                throw BridgeFailure(CoreStoreError.Invalid)
            }
            if (draft.startsWith("supersede:") && supersedeExpectedId == null) {
                throw BridgeFailure(CoreStoreError.Invalid)
            }
            val active = existingTrials.filter { it.getString("state") in ACTIVE_TRIAL_PHASES }
            if (active.size > 1) throw BridgeFailure(CoreStoreError.Stale)
            val runningTrial = active.singleOrNull()
            val newTrialId = "T-$nextNumber"
            if (runningTrial != null) {
                val runningId = runningTrial.getJSONObject("protocol").getString("trialId")
                if (supersedeExpectedId != runningId || (commandTrialId != null && commandTrialId != runningId)) {
                    throw BridgeFailure(CoreStoreError.Stale)
                }
            } else if (supersedeExpectedId != null || commandTrialId != null) {
                throw BridgeFailure(CoreStoreError.Stale)
            }

            val newHypothesisId = "H-$nextNumber"
            val direction = explicitDirection ?: if (metric == "RHR_BPM") "DECREASE" else "INCREASE"
            val protocolObj = JSONObject()
                .put("trialId", newTrialId)
                .put("hypothesisId", newHypothesisId)
                .put("hypothesisStatement", "$compound shifts $metric")
                .put("competingHypothesis", "H0: No systematic shift beyond day-to-day variation")
                .put("compound", compound)
                .put("doseMg", doseMg)
                .put("timingRule", timingRule)
                .put("primaryMetric", metric)
                .put("expectedDirection", direction)
                .put("baselineDaysRequired", baselineDays)
                .put("activeDaysRequired", activeDays)
                .put("washoutDays", washoutDays)
                .put("minAdherencePct", 80.0)
                .put("maxConfounderOverlapPct", 25.0)
                .put("frozenAtEpochSec", nowSec)
                .put("notes", notes)
                .put("crossoverBlocks", 1)

            val newTrialObj = JSONObject()
                .put("protocol", protocolObj)
                .put("state", "BASELINE_GATE")
                .put("baselineObservations", JSONArray())
                .put("activeObservations", JSONArray())
                .put("washoutObservations", JSONArray())
                .put("washoutBreachCount", 0)
                .put(
                    "transitions",
                    JSONArray().put(
                        JSONObject()
                            .put("from", "HYPOTHESIS")
                            .put("to", "BASELINE_GATE")
                            .put("timestampSec", nowSec)
                            .put("note", "Enrolled baseline gate"),
                    ),
                )

            return commit(newTrialObj, activate = true, replacing = supersedeExpectedId)
        }

        if (draft.startsWith("active_taken:") || draft.startsWith("active_missed:")) {
            val trial = locateActiveTargetTrial(existingTrials, commandTrialId, protocolId)
                ?: throw BridgeFailure(CoreStoreError.Invalid)
            val date = parseIsoDayOrInvalid(draft.substringAfter(':'))
            if (commandTrialId == null || trial.getString("state") != "ACTIVE_STACK" || date > day) {
                throw BridgeFailure(CoreStoreError.Refused)
            }
            // Answer the saved measurement shown on the card, even if the selected day has
            // since changed. Never re-read a newer metric or replace an explicit answer.
            val active = trial.getJSONArray("activeObservations")
            val observation = (0 until active.length()).map { active.getJSONObject(it) }
                .singleOrNull { it.getString("date") == date.toString() }
                ?: throw BridgeFailure(CoreStoreError.Refused)
            if (!observation.isNull("doseTaken") || !observation.getDouble("metricValue").isFinite()) {
                throw BridgeFailure(CoreStoreError.Refused)
            }
            observation.put("doseTaken", draft.startsWith("active_taken:"))
            return commit(trial)
        }

        if (draft == "autoObserve" || draft == "record_observation" || draft == "record_clean" ||
            draft.startsWith("record_observation:") || draft.startsWith("observe:")
        ) {
            val targetTrial = locateActiveTargetTrial(existingTrials, commandTrialId, protocolId)
                ?: throw BridgeFailure(CoreStoreError.Invalid)
            val protocol = targetTrial.getJSONObject("protocol")
            val primaryMetric = protocol.getString("primaryMetric")

            val clean = draft == "record_clean"
            if (clean && targetTrial.getString("state") != "WASHOUT") throw BridgeFailure(CoreStoreError.Invalid)
            val (obsDay, explicitMetricVal) = if (clean) day to null else parseObservationDraft(draft, day)
            val metricValue = explicitMetricVal ?: readNextNightPrimaryMetricOrThrow(obsDay, primaryMetric)

            val metabolicReply = read("biohack.metabolicRead") {
                put("op", "metabolicLog")
                put("date", obsDay.toString())
            }
            val obsConfounders = JSONArray()
            val logRaw = metabolicReply.optString("payloadJson", "").takeIf { it.isNotBlank() && it != "null" }
            if (logRaw != null) {
                val arr = JSONObject(logRaw).optJSONArray("confounders") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val code = arr.getString(i)
                    if (code in VALID_CONFOUNDER_TYPES) obsConfounders.put(code)
                }
            }

            val phaseState = targetTrial.getString("state")
            val arrayKey = when (phaseState) {
                "BASELINE_GATE" -> "baselineObservations"
                "ACTIVE_STACK" -> "activeObservations"
                "WASHOUT" -> "washoutObservations"
                else -> throw BridgeFailure(CoreStoreError.Invalid)
            }
            // Advancing does not make the same measured night a second observation.
            for (key in listOf("baselineObservations", "activeObservations", "washoutObservations")) {
                if (key == arrayKey) continue
                val other = targetTrial.optJSONArray(key) ?: continue
                if ((0 until other.length()).any { other.getJSONObject(it).getString("date") == obsDay.toString() }) {
                    throw BridgeFailure(CoreStoreError.Refused)
                }
            }
            val newObs = JSONObject()
                .put("date", obsDay.toString())
                .put("metricValue", metricValue)
                .put("confounders", obsConfounders)
            if (clean) newObs.put("doseTaken", false)

            val existingArr = targetTrial.optJSONArray(arrayKey) ?: JSONArray()
            val updatedArr = JSONArray()
            var replaced = false
            for (i in 0 until existingArr.length()) {
                val item = existingArr.getJSONObject(i)
                if (item.optString("date", "") == obsDay.toString()) {
                    if (clean && item.opt("doseTaken") == true) throw BridgeFailure(CoreStoreError.Refused)
                    // Recording a metric is not an adherence report. Keep any dose evidence.
                    if (!item.isNull("doseTaken")) newObs.put("doseTaken", item.getBoolean("doseTaken"))
                    if (logRaw == null && item.has("confounders")) newObs.put("confounders", item.getJSONArray("confounders"))
                    updatedArr.put(newObs)
                    replaced = true
                } else {
                    updatedArr.put(item)
                }
            }
            if (!replaced) updatedArr.put(newObs)
            targetTrial.put(arrayKey, updatedArr)

            return commit(targetTrial)
        }

        // Only an audit can issue a verdict. Ending early preserves the trial without creating evidence.
        if (draft == "advance_phase" || draft == "advance" ||
            draft == "finalize_verdict" || draft == "end" || draft.startsWith("end:")
        ) {
            val targetTrial = locateActiveTargetTrial(existingTrials, commandTrialId, protocolId)
                ?: throw BridgeFailure(CoreStoreError.Invalid)
            val currentState = targetTrial.getString("state")

            if (draft == "finalize_verdict" && currentState != "VERDICT_AUDIT") {
                throw BridgeFailure(CoreStoreError.Invalid)
            }
            if (draft == "end" || draft.startsWith("end:")) {
                if (draft != "end" && !draft.substringAfter(':').trim().equals("INCONCLUSIVE", ignoreCase = true)) {
                    throw BridgeFailure(CoreStoreError.Invalid)
                }
                appendTrialTransition(targetTrial, currentState, "INCONCLUSIVE", nowSec, "Ended before verdict audit")
                return commit(targetTrial)
            }

            if (phaseProgress(targetTrial, day)?.ready == false) throw BridgeFailure(CoreStoreError.Refused)
            val nextState = when (currentState) {
                "HYPOTHESIS" -> "BASELINE_GATE"
                "BASELINE_GATE" -> "ACTIVE_STACK"
                "ACTIVE_STACK" -> "WASHOUT"
                "WASHOUT" -> "VERDICT_AUDIT"
                "VERDICT_AUDIT" -> null // triggers audited terminal verdict + EvidenceEntry below
                else -> throw BridgeFailure(CoreStoreError.Invalid)
            }

            if (nextState != null) {
                appendTrialTransition(targetTrial, currentState, nextState, nowSec, "Advanced to $nextState")
                return commit(targetTrial)
            }

            // SqliteBiohackStore.writeTrial persists the embedded evidence in the same transaction.
            val audited = auditTrial(TrialJsonCodec.decodeTrial(targetTrial.toString()), "E-$nextNumber", nowSec)
            val evidence = checkNotNull(audited.evidence)
            targetTrial.put("evidence", JSONObject(TrialJsonCodec.encodeEvidence(evidence)))
            appendTrialTransition(targetTrial, currentState, audited.state.name, nowSec, evidence.rationale)

            return commit(targetTrial)
        }

        // Reject any unrecognized draft token without mutating store
        throw BridgeFailure(CoreStoreError.Invalid)
    }

    private fun parseJsonPayloadObjects(arr: JSONArray): List<JSONObject> {
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(JSONObject(arr.getString(i)))
        }
        return out
    }

    private fun computeNextTrialNumber(trials: List<JSONObject>, evidence: List<JSONObject>): Int {
        var maxNum = 100
        fun scan(raw: String) {
            val n = raw.trim().substringAfterLast('-', "").toIntOrNull()
            if (n != null && n > maxNum) maxNum = n
        }
        for (t in trials) {
            val po = t.optJSONObject("protocol")
            if (po != null) {
                scan(po.optString("trialId", ""))
                scan(po.optString("hypothesisId", ""))
            }
            val ev = t.optJSONObject("evidence")
            if (ev != null) {
                scan(ev.optString("evidenceId", ""))
                scan(ev.optString("trialId", ""))
                scan(ev.optString("hypothesisId", ""))
            }
        }
        for (ev in evidence) {
            scan(ev.optString("evidenceId", ""))
            scan(ev.optString("trialId", ""))
            scan(ev.optString("hypothesisId", ""))
        }
        return maxNum + 1
    }

    private fun locateActiveTargetTrial(
        trials: List<JSONObject>,
        commandTrialId: String?,
        protocolId: String,
    ): JSONObject? {
        val explicitId = commandTrialId ?: protocolId.takeIf { it.startsWith("T-") }
        return if (explicitId != null) {
            trials.firstOrNull {
                it.optJSONObject("protocol")?.optString("trialId", "") == explicitId &&
                    it.optString("state", "") in ACTIVE_TRIAL_PHASES
            }
        } else {
            trials.firstOrNull { it.optString("state", "") in ACTIVE_TRIAL_PHASES }
        }
    }

    private fun parseObservationDraft(draft: String, defaultDay: LocalDate): Pair<LocalDate, Double?> {
        if (draft == "autoObserve" || draft == "record_observation") return defaultDay to null
        if (draft.startsWith("record_observation:")) {
            val rest = draft.removePrefix("record_observation:").trim()
            if (rest.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
            val segments = rest.split(':')
            if (segments.size > 2 || segments.last().isBlank()) throw BridgeFailure(CoreStoreError.Invalid)
            val obsDay = parseIsoDayOrInvalid(segments[0])
            val explicitVal = if (segments.size >= 2) {
                val parsed = segments[1].trim().toDoubleOrNull()
                if (parsed == null || !parsed.isFinite()) throw BridgeFailure(CoreStoreError.Invalid)
                parsed
            } else {
                null
            }
            return obsDay to explicitVal
        }
        if (draft.startsWith("observe:")) {
            val rest = draft.removePrefix("observe:").trim()
            if (rest.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
            val segments = rest.split(':')
            if (segments.size > 2 || segments.last().isBlank()) throw BridgeFailure(CoreStoreError.Invalid)
            val parsed = segments[0].trim().toDoubleOrNull()
            if (parsed == null || !parsed.isFinite()) throw BridgeFailure(CoreStoreError.Invalid)
            val obsDay = if (segments.size >= 2 && segments[1].isNotBlank()) {
                parseIsoDayOrInvalid(segments[1])
            } else {
                defaultDay
            }
            return obsDay to parsed
        }
        throw BridgeFailure(CoreStoreError.Invalid)
    }

    private fun readNextNightPrimaryMetricOrThrow(doseDay: LocalDate, primaryMetric: String): Double {
        if (!isRuntimeRunning()) throw BridgeFailure(CoreStoreError.Unavailable)
        val nextNightIso = doseDay.plusDays(1).toString()
        val raw = invokeRuntimeCall("read.day", JSONObject().put("day", nextNightIso).toString())
            ?: throw BridgeFailure(CoreStoreError.Unavailable)
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") throw BridgeFailure(CoreStoreError.Unavailable)
        val obj = JSONObject(trimmed)
        if (obj.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(obj.optString("error")))
        val field = when (primaryMetric) {
            "HRV_MS" -> "hrv"
            "RHR_BPM" -> "restingHr"
            "DEEP_SLEEP_MIN" -> "deepMinutes"
            "RECOVERY_PCT" -> "charge"
            else -> throw BridgeFailure(CoreStoreError.Invalid)
        }
        if (!obj.has(field) || obj.isNull(field)) throw BridgeFailure(CoreStoreError.Unavailable)
        val value = obj.getDouble(field)
        if (!value.isFinite()) throw BridgeFailure(CoreStoreError.Decode)
        return value
    }

    private fun appendTrialTransition(
        trialObj: JSONObject,
        fromState: String,
        toState: String,
        nowSec: Long,
        note: String,
    ) {
        val transitions = trialObj.optJSONArray("transitions") ?: JSONArray()
        transitions.put(
            JSONObject()
                .put("from", fromState)
                .put("to", toState)
                .put("timestampSec", nowSec)
                .put("note", note),
        )
        trialObj.put("state", toState)
        trialObj.put("transitions", transitions)
    }

    private fun phaseProgress(record: JSONObject, day: LocalDate): TrialPhaseProgress? {
        val trial = TrialJsonCodec.decodeTrial(record.toString())
        val plan = trial.protocol
        return when (trial.state) {
            ProtocolState.BASELINE_GATE ->
                TrialPhaseProgress(plan.trialId, trial.baselineObservations.size, plan.baselineDaysRequired)
            ProtocolState.ACTIVE_STACK -> {
                val unanswered = trial.activeObservations
                    .filter { it.doseTaken == null && it.date <= day.toString() }
                    .maxOfOrNull { it.date }
                TrialPhaseProgress(plan.trialId, trial.activeObservations.size, plan.activeDaysRequired, unanswered)
            }
            ProtocolState.WASHOUT ->
                TrialPhaseProgress(plan.trialId, trial.consecutiveCleanWashoutDays, plan.washoutDays)
            else -> null
        }
    }

    private fun trialOutcome(evidence: JSONObject): TrialOutcome {
        val effect = evidence.optJSONObject("effect")
        fun value(key: String) = effect?.optDouble(key)?.takeIf { it.isFinite() }
        return TrialOutcome(value("pointEstimate"), value("ciLower95"), value("ciUpper95"),
            evidence.optString("rationale", "").takeIf { it.isNotBlank() })
    }

    private fun auditTrial(trial: TrialRecord, evidenceId: String, nowSec: Long): TrialRecord {
        // Older clients could reach audit without completing earlier phases. A terminal
        // finding requires distinct, ordered days and the frozen requirements as stored.
        val plan = trial.protocol
        val baseline = trial.baselineObservations
        val active = trial.activeObservations
        val washout = trial.washoutObservations
        if (trial.state != ProtocolState.VERDICT_AUDIT || trial.evidence != null ||
            baseline.size < plan.baselineDaysRequired || active.size < plan.activeDaysRequired ||
            trial.consecutiveCleanWashoutDays < plan.washoutDays
        ) throw BridgeFailure(CoreStoreError.Refused)
        val dates = listOf(baseline, active, washout).flatMap { phase ->
            phase.map { parseIsoDayOrInvalid(it.date) }.sorted()
        }
        if (dates.zipWithNext().any { (a, b) -> a >= b }) throw BridgeFailure(CoreStoreError.Refused)

        // Use the same morning range as GooseCore.applyTrial. Both reads must succeed
        // in one scope, even when the answer is an empty history.
        if (!isRuntimeRunning()) throw BridgeFailure(CoreStoreError.Unavailable)
        val scope = CoreRuntime.readerScopeSnapshot()
        val firstNight = dates.first().minusDays(60)
        val lastNight = dates.last().plusDays(1)
        val range = JSONObject().put("from", firstNight.toString()).put("to", lastNight.toString()).toString()
        val leftOut = parseDaysLeftOut(invokeRuntimeCall("read.daysLeftOut", range)
            ?: throw BridgeFailure(CoreStoreError.Storage))
        val raw = invokeRuntimeCall("read.dailyRows", range) ?: throw BridgeFailure(CoreStoreError.Storage)
        val history = trialHistory(raw, plan.primaryMetric, firstNight, lastNight)
        val result = Nof1ProtocolEngine.finalizeVerdict(
            trial, evidenceId, fullHistorySeries = history, nowSec = nowSec, leftOut = leftOut,
        )
        if (CoreRuntime.readerScopeSnapshot() != scope) throw BridgeFailure(CoreStoreError.Stale)
        return result
    }

    private fun trialHistory(raw: String, metric: PrimaryMetric, from: LocalDate, to: LocalDate): List<DatedMetric> {
        if (raw.trimStart().startsWith("{")) {
            val error = JSONObject(raw).optString("error")
            throw BridgeFailure(if (error.isBlank()) CoreStoreError.Decode else CoreStoreError.fromWireCode(error))
        }
        // read.dailyRows includes deep minutes separately from total sleep and keeps missing fields absent.
        val field = when (metric) {
            PrimaryMetric.HRV_MS -> "avgHrv"
            PrimaryMetric.RHR_BPM -> "restingHr"
            PrimaryMetric.DEEP_SLEEP_MIN -> "deepMin"
            PrimaryMetric.RECOVERY_PCT -> "recovery"
        }
        val rows = JSONArray(raw)
        return buildList {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val night = parseIsoDayOrInvalid(row.getString("day"))
                if (night !in from..to) throw BridgeFailure(CoreStoreError.Decode)
                if (row.isNull(field)) continue
                val value = (row.get(field) as? Number)?.toDouble()
                if (value == null || !value.isFinite()) throw BridgeFailure(CoreStoreError.Decode)
                add(DatedMetric(night.minusDays(1).toString(), value))
            }
        }
    }

    private data class WireJournalRow(
        val day: String,
        val question: String,
        val answeredYes: Boolean,
        val notes: String?,
        val numericValue: Double?,
    ) {
        val effectiveYes: Boolean
            get() = answeredYes && (numericValue == null || numericValue > 0.0)
    }

    // CoreCall.journal.day returns a range envelope. Its day may be the clock day, even
    // for a historical range, so match the requested bounds against from/to.
    private fun parseJournalDayRows(raw: String, from: LocalDate, to: LocalDate): List<WireJournalRow> {
        val envelope = JSONObject(raw)
        if (envelope.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(envelope.optString("error")))
        decodeJournalDate(envelope)
        if (envelope.opt("from") != from.toString() || envelope.opt("to") != to.toString()) {
            throw BridgeFailure(CoreStoreError.Decode)
        }
        val entries = envelope.getJSONArray("entries")
        return List(entries.length()) { i ->
            val row = entries.getJSONObject(i)
            val day = decodeJournalDate(row)
            val question = row.opt("question") as? String
            val yes = row.opt("answeredYes") as? Boolean
            if (day !in from..to || question.isNullOrBlank() || yes == null) {
                throw BridgeFailure(CoreStoreError.Decode)
            }
            val number = if (row.isNull("numericValue")) null else {
                (row.opt("numericValue") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    ?: throw BridgeFailure(CoreStoreError.Decode)
            }
            val notes = if (row.isNull("notes")) null else {
                row.opt("notes") as? String ?: throw BridgeFailure(CoreStoreError.Decode)
            }
            WireJournalRow(day.toString(), question, yes, notes, number)
        }
    }

    private fun decodeJournalDate(obj: JSONObject): LocalDate =
        runCatching { LocalDate.parse(obj.getString("day")) }.getOrElse {
            throw BridgeFailure(CoreStoreError.Decode)
        }

    private fun parseDaysLeftOut(raw: String): Set<String> {
        val trimmed = raw.trim()
        val arr = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                if (obj.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(obj.optString("error")))
                if (!obj.has("days") || obj.isNull("days")) throw BridgeFailure(CoreStoreError.Decode)
                obj.getJSONArray("days")
            }
            else -> throw BridgeFailure(CoreStoreError.Decode)
        }
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val dayIso = arr.getString(i).trim()
            runCatching { LocalDate.parse(dayIso) }.getOrElse {
                throw BridgeFailure(CoreStoreError.Decode)
            }
            out.add(dayIso)
        }
        return out
    }

    private fun parseSeriesPoints(raw: String, from: LocalDate, to: LocalDate): Map<String, Double> {
        val trimmed = raw.trim()
        val arr = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                if (obj.has("error")) throw BridgeFailure(CoreStoreError.fromWireCode(obj.optString("error")))
                if (obj.has("points") && !obj.isNull("points")) {
                    obj.getJSONArray("points")
                } else if (obj.has("entries") && !obj.isNull("entries")) {
                    obj.getJSONArray("entries")
                } else {
                    throw BridgeFailure(CoreStoreError.Decode)
                }
            }
            else -> throw BridgeFailure(CoreStoreError.Decode)
        }
        val out = LinkedHashMap<String, Double>(arr.length())
        for (i in 0 until arr.length()) {
            val pt = arr.getJSONObject(i)
            if (!pt.has("day") || pt.isNull("day") || !pt.has("value") || pt.isNull("value")) {
                throw BridgeFailure(CoreStoreError.Decode)
            }
            val day = decodeJournalDate(pt)
            if (day !in from..to) throw BridgeFailure(CoreStoreError.Decode)
            if (pt.optBoolean("isOpen") || pt.optBoolean("isBeingWorkedOut")) continue
            val v = pt.getDouble("value")
            if (v.isFinite()) out[day.toString()] = v
        }
        return out
    }

    private fun resolveCoreMetricKey(outcome: String): String {
        val lower = outcome.lowercase(Locale.US)
        return when {
            lower.contains("hrv") -> "hrv"
            lower.contains("rhr") || lower.contains("resting") -> "restingHr"
            lower.contains("sleep") -> "sleepMinutes"
            else -> "charge"
        }
    }

    private fun parseCanonicalMutationSpec(
        spec: String,
        dayIso: String,
        draftMode: String,
    ): Pair<JSONObject, String> {
        val trimmedSpec = spec.trim()
        if (trimmedSpec.isEmpty()) throw BridgeFailure(CoreStoreError.Invalid)
        val row = JSONObject().put("day", dayIso)
        return when {
            draftMode == "numeric" -> {
                val sep = trimmedSpec.lastIndexOf('=')
                if (sep <= 0) throw BridgeFailure(CoreStoreError.Invalid)
                val q = trimmedSpec.substring(0, sep).trim()
                val num = trimmedSpec.substring(sep + 1).trim().toDoubleOrNull()
                    ?: throw BridgeFailure(CoreStoreError.Invalid)
                if (q.isEmpty() || isDailyNoteKey(q) || !num.isFinite() || num < 0.0) {
                    throw BridgeFailure(CoreStoreError.Invalid)
                }
                row.put("question", q)
                    .put("answeredYes", num > 0.0)
                    .put("numericValue", num) to q
            }
            draftMode.startsWith("numeric:") -> {
                val num = draftMode.removePrefix("numeric:").trim().toDoubleOrNull()
                    ?: throw BridgeFailure(CoreStoreError.Invalid)
                if (!num.isFinite() || num < 0.0) throw BridgeFailure(CoreStoreError.Invalid)
                if (isDailyNoteKey(trimmedSpec)) throw BridgeFailure(CoreStoreError.Invalid)
                row.put("question", trimmedSpec)
                    .put("answeredYes", num > 0.0)
                    .put("numericValue", num) to trimmedSpec
            }
            draftMode == "bool:true" -> {
                val q = trimmedSpec.removeSuffix("=true").trim()
                if (q.isEmpty() || isDailyNoteKey(q) || q.endsWith("=false")) throw BridgeFailure(CoreStoreError.Invalid)
                row.put("question", q).put("answeredYes", true) to q
            }
            draftMode == "bool:false" -> {
                val q = trimmedSpec.removeSuffix("=false").trim()
                if (q.isEmpty() || isDailyNoteKey(q) || q.endsWith("=true")) throw BridgeFailure(CoreStoreError.Invalid)
                row.put("question", q).put("answeredYes", false) to q
            }
            draftMode == "batch" -> {
                when {
                    trimmedSpec.endsWith("=true") -> {
                        val q = trimmedSpec.removeSuffix("=true").trim()
                        if (q.isEmpty() || isDailyNoteKey(q)) throw BridgeFailure(CoreStoreError.Invalid)
                        row.put("question", q).put("answeredYes", true) to q
                    }
                    trimmedSpec.endsWith("=false") -> {
                        val q = trimmedSpec.removeSuffix("=false").trim()
                        if (q.isEmpty() || isDailyNoteKey(q)) throw BridgeFailure(CoreStoreError.Invalid)
                        row.put("question", q).put("answeredYes", false) to q
                    }
                    else -> throw BridgeFailure(CoreStoreError.Invalid)
                }
            }
            else -> throw BridgeFailure(CoreStoreError.Invalid)
        }
    }

    private fun sampleVariance(values: List<Double>, mean: Double): Double {
        if (values.size <= 1) return 0.0
        var sumSq = 0.0
        for (v in values) {
            val diff = v - mean
            sumSq += diff * diff
        }
        return sumSq / (values.size - 1).toDouble()
    }

}
