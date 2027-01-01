package com.noop.data

import android.content.Context
import com.noop.NoopApplication
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.ble.PuffinExperiment
import com.noop.core.CoreDietPlan
import com.noop.domain.JournalCatalogItem
import com.noop.domain.JournalGroup
import com.noop.domain.JournalKind
import com.noop.domain.decodeJournalCatalog
import com.noop.domain.encodeJournalCatalog
import com.noop.domain.journalItemOf
import com.noop.domain.loadJournalCatalogItems
import com.noop.domain.migrateLegacyJournalCatalog
import com.noop.domain.normJournalKey
import com.noop.domain.saveJournalCatalogItems
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.util.Calendar
import kotlin.math.truncate

/**
 * The `settings.json` payload inside a `.noopbak` backup (#1000) and its unified cross-platform
 * PortableSettings v2 contract (`DC-DUR-016..018`, `020..021`, `031..057`) — the Android twin of
 * Swift `WhoopStore.BackupSettings`.
 *
 * Root payloads preserve the flat 28-key legacy `settings.json` shape byte-for-byte when only base v1
 * keys are present, and place the 15 optional v2 settings inside `"portableV2": {"version": 2, "fields": {...}}`.
 * [BackupSettingsCodec] is pure JVM (no Android [Context]); [BackupSettingsBridge] owns the
 * [android.content.SharedPreferences] projection and unprojected-payload retention bag.
 */
object BackupSettingsCodec {

    /** Canonical entry name inside the `.noopbak` ZIP. Matches the Apple exporter byte-for-byte. */
    const val ENTRY_NAME = "settings.json"
    const val PORTABLE_V2_KEY = "portableV2"
    const val PORTABLE_V2_VERSION = 2

    /** Legacy JSON kinds for the 28 flat base v1 keys. */
    enum class Kind { INT, DOUBLE, STRING }

    /** Extended value kinds across base v1 and portable v2 descriptors. */
    enum class PortableValueKind { INT, DOUBLE, STRING, BOOLEAN, INT_ARRAY, INT_MAP, OBJECT }

    /** Single-owner field descriptor shared 1:1 with Swift `BackupSettings.PortableFieldDescriptor`. */
    data class PortableFieldDescriptor(
        val key: String,
        val schemaVersion: Int,
        val valueKind: PortableValueKind,
        val legacyKind: Kind? = null,
        val retainsUnsupportedPayload: Boolean = false,
    )

    /** Distinct per-field skip categories (`DC-DUR-018`). */
    enum class SkipReason {
        MISSING_MEMBER,
        INVALID_CONTAINER,
        UNSUPPORTED_VERSION,
        UNKNOWN_KEY,
        WRONG_KIND,
        MALFORMED,
    }

    /** Structured outcome of decoding or applying `settings.json` (`R2`, `DC-DUR-018`). */
    data class FieldReport(
        val applied: Set<String> = emptySet(),
        val skipped: Map<String, SkipReason> = emptyMap(),
        val pending: Set<String> = emptySet(),
    )

    data class DecodeOutcome(
        val values: Map<String, Any>,
        val report: FieldReport,
    )

    /** Canonical 28 base v1 + 15 portable v2 descriptor table (`DC-DUR-016`, `DC-DUR-017`, `DC-DUR-031..057`). */
    object PortableSettings {
        const val SCHEMA_VERSION = 2

        val baseDescriptors: List<PortableFieldDescriptor> = listOf(
            PortableFieldDescriptor("profile.age", 1, PortableValueKind.INT, Kind.INT),
            PortableFieldDescriptor("profile.sex", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("profile.weightKg", 1, PortableValueKind.DOUBLE, Kind.DOUBLE),
            PortableFieldDescriptor("profile.heightCm", 1, PortableValueKind.DOUBLE, Kind.DOUBLE),
            PortableFieldDescriptor("profile.waistCm", 1, PortableValueKind.DOUBLE, Kind.DOUBLE),
            PortableFieldDescriptor("profile.hrMax", 1, PortableValueKind.INT, Kind.INT),
            PortableFieldDescriptor("profile.zoneMode", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.zonePercentEdges", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.zoneBpmEdges", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.hrZoneThresholds", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("units.system", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("units.distance", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("units.temperature", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("units.skinTempDisplay", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("training.weightUnit", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("effort.scale", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("dayCycle.mode", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("sleep.stagerMethod", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("today.hostedCards", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("workout.guidance.plan", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("workout.guidance.templates", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("journal.customBehaviors", 1, PortableValueKind.STRING, Kind.STRING),
            PortableFieldDescriptor("energy.bmrFormulaLog", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.vo2maxManual", 1, PortableValueKind.DOUBLE, Kind.DOUBLE, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.vo2maxManualDay", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.vo2maxManualWeightKg", 1, PortableValueKind.DOUBLE, Kind.DOUBLE, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("profile.activityLevelOverride", 1, PortableValueKind.INT, Kind.INT, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("goals.bundle", 1, PortableValueKind.STRING, Kind.STRING, retainsUnsupportedPayload = true),
        )

        val portableV2Descriptors: List<PortableFieldDescriptor> = listOf(
            PortableFieldDescriptor("goose.sleepPlanner.wakeMinutes", 2, PortableValueKind.INT),
            PortableFieldDescriptor("goose.sleepPlanner.targetPercent", 2, PortableValueKind.INT),
            PortableFieldDescriptor("alarm.weekdays", 2, PortableValueKind.INT_ARRAY, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("targetOverrides", 2, PortableValueKind.INT_MAP, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("food.plan", 2, PortableValueKind.STRING),
            PortableFieldDescriptor("goose.food.planBurnKcal", 2, PortableValueKind.DOUBLE),
            PortableFieldDescriptor("goose.prefs.phase_output_mode", 2, PortableValueKind.STRING, retainsUnsupportedPayload = true),
            PortableFieldDescriptor("journal.catalogue", 2, PortableValueKind.OBJECT),
            PortableFieldDescriptor("goose.prefs.pure_oled", 2, PortableValueKind.BOOLEAN),
            PortableFieldDescriptor("goose.prefs.high_contrast", 2, PortableValueKind.BOOLEAN),
            PortableFieldDescriptor("goose.prefs.mono_tint", 2, PortableValueKind.BOOLEAN),
            PortableFieldDescriptor("goose.prefs.piezo_sound", 2, PortableValueKind.BOOLEAN),
            PortableFieldDescriptor("goose.prefs.piezo_haptics", 2, PortableValueKind.BOOLEAN),
            PortableFieldDescriptor("goose.prefs.hide_dose_names", 2, PortableValueKind.BOOLEAN),
            PortableFieldDescriptor("goose.prefs.tabular_numerals", 2, PortableValueKind.BOOLEAN),
        )

        val allDescriptors: List<PortableFieldDescriptor> = baseDescriptors + portableV2Descriptors

        val baseByKey: Map<String, PortableFieldDescriptor> = baseDescriptors.associateBy { it.key }
        val portableV2ByKey: Map<String, PortableFieldDescriptor> = portableV2Descriptors.associateBy { it.key }

        val baseKeys: Set<String> = baseDescriptors.mapTo(LinkedHashSet()) { it.key }
        val portableV2Keys: Set<String> = portableV2Descriptors.mapTo(LinkedHashSet()) { it.key }
        val allKeys: Set<String> = allDescriptors.mapTo(LinkedHashSet()) { it.key }

        /** Rejects omitted or unregistered platform descriptor bindings (`DC-DUR-017`). */
        fun verifyBindingKeys(boundKeys: Set<String>, includePortableV2: Boolean = true) {
            val expected = if (includePortableV2) allKeys else baseKeys
            val missing = (expected - boundKeys).sorted()
            val unexpected = (boundKeys - expected).sorted()
            require(missing.isEmpty() && unexpected.isEmpty()) {
                "PortableSettings binding mismatch (missing=$missing, unexpected=$unexpected)"
            }
        }
    }

    /**
     * Unified 28-key flat whitelist derived directly from [PortableSettings.baseDescriptors],
     * mirroring Swift `BackupSettings.whitelist` 1:1 (`DC-DUR-016`, `DC-DUR-017`).
     */
    val WHITELIST: Map<String, Kind> = LinkedHashMap<String, Kind>().apply {
        for (desc in PortableSettings.baseDescriptors) {
            desc.legacyKind?.let { put(desc.key, it) }
        }
    }

    /**
     * Encodes valid base v1 keys flat at root and valid portable v2 keys inside `"portableV2"`,
     * returning `null` when neither base v1 nor portable v2 values are present.
     */
    fun encode(values: Map<String, Any?>): String? {
        val obj = JSONObject()
        for (desc in PortableSettings.baseDescriptors) {
            val kind = desc.legacyKind ?: continue
            val raw = values[desc.key] ?: continue
            when (val res = validateBaseValue(raw, desc.key, kind)) {
                is ValidationResult.Valid -> obj.put(desc.key, res.jsonValue)
                else -> Unit
            }
        }

        val v2Fields = JSONObject()
        val existingEnvelope = values[PORTABLE_V2_KEY]
        val nestedMap: Map<*, *>? = when (existingEnvelope) {
            is JSONObject -> existingEnvelope.optJSONObject("fields")?.let { fieldsObj ->
                fieldsObj.keys().asSequence().associateWith { k -> fieldsObj.opt(k) }
            }
            is Map<*, *> -> existingEnvelope["fields"] as? Map<*, *>
            else -> null
        }
        if (nestedMap != null) {
            for (desc in PortableSettings.portableV2Descriptors) {
                val raw = nestedMap[desc.key] ?: continue
                if (valResToJson(validatePortableV2Value(raw, desc.key)) != null) {
                    v2Fields.put(desc.key, (validatePortableV2Value(raw, desc.key) as ValidationResult.Valid).jsonValue)
                }
            }
        }
        for (desc in PortableSettings.portableV2Descriptors) {
            if (!values.containsKey(desc.key)) continue
            val raw = values[desc.key] ?: continue
            when (val res = validatePortableV2Value(raw, desc.key)) {
                is ValidationResult.Valid -> v2Fields.put(desc.key, res.jsonValue)
                else -> Unit
            }
        }

        if (v2Fields.length() > 0) {
            obj.put(
                PORTABLE_V2_KEY,
                JSONObject()
                    .put("version", PORTABLE_V2_VERSION)
                    .put("fields", v2Fields),
            )
        }
        return if (obj.length() == 0) null else obj.toString()
    }

    /**
     * Decodes a `settings.json` payload down to its validated base v1 + portable v2 values.
     * Malformed JSON, unknown keys, wrong-typed values, and domain violations degrade to omitted keys.
     */
    fun decode(json: String): Map<String, Any> = decodeWithReport(json).values

    /**
     * Decodes a nullable `settings.json` payload and returns both the validated values map and
     * a structured [FieldReport] (`DC-DUR-018`).
     */
    fun decodeWithReport(json: String?): DecodeOutcome {
        if (json == null) {
            return DecodeOutcome(
                values = emptyMap(),
                report = FieldReport(skipped = mapOf(ENTRY_NAME to SkipReason.MISSING_MEMBER)),
            )
        }
        val trimmed = json.trim()
        if (!trimmed.startsWith("{")) {
            return DecodeOutcome(
                values = emptyMap(),
                report = FieldReport(skipped = mapOf(ENTRY_NAME to SkipReason.INVALID_CONTAINER)),
            )
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return DecodeOutcome(
                values = emptyMap(),
                report = FieldReport(skipped = mapOf(ENTRY_NAME to SkipReason.INVALID_CONTAINER)),
            )

        val out = LinkedHashMap<String, Any>()
        val applied = LinkedHashSet<String>()
        val skipped = LinkedHashMap<String, SkipReason>()
        val hasPortableEnvelope = obj.has(PORTABLE_V2_KEY)

        val rootKeys = obj.keys().asSequence().toList().sorted()
        for (key in rootKeys) {
            val raw = obj.opt(key)
            if (key == PORTABLE_V2_KEY) {
                if (raw == null || raw === JSONObject.NULL || raw !is JSONObject) {
                    skipped[PORTABLE_V2_KEY] = SkipReason.WRONG_KIND
                    continue
                }
                val version = coerceInt(raw.opt("version"))
                if (version == null) {
                    skipped[PORTABLE_V2_KEY] = SkipReason.MALFORMED
                    continue
                }
                if (version != PORTABLE_V2_VERSION) {
                    skipped[PORTABLE_V2_KEY] = SkipReason.UNSUPPORTED_VERSION
                    continue
                }
                val fieldsObj = raw.opt("fields")
                if (fieldsObj == null || fieldsObj === JSONObject.NULL || fieldsObj !is JSONObject) {
                    skipped[PORTABLE_V2_KEY] = SkipReason.MALFORMED
                    continue
                }
                for (fieldKey in fieldsObj.keys().asSequence().toList().sorted()) {
                    val desc = PortableSettings.portableV2ByKey[fieldKey]
                    if (desc == null) {
                        skipped[fieldKey] = SkipReason.UNKNOWN_KEY
                        continue
                    }
                    when (val res = validatePortableV2Value(fieldsObj.opt(fieldKey), fieldKey)) {
                        is ValidationResult.Valid -> {
                            out[fieldKey] = res.kotlinValue
                            applied.add(fieldKey)
                        }
                        ValidationResult.WrongKind -> skipped[fieldKey] = SkipReason.WRONG_KIND
                        ValidationResult.Malformed -> skipped[fieldKey] = SkipReason.MALFORMED
                    }
                }
                continue
            }

            val baseDesc = PortableSettings.baseByKey[key]
            if (baseDesc != null && baseDesc.legacyKind != null) {
                when (val res = validateBaseValue(raw, key, baseDesc.legacyKind)) {
                    is ValidationResult.Valid -> {
                        out[key] = res.kotlinValue
                        applied.add(key)
                    }
                    ValidationResult.WrongKind -> skipped[key] = SkipReason.WRONG_KIND
                    ValidationResult.Malformed -> skipped[key] = SkipReason.MALFORMED
                }
                continue
            }

            if (!hasPortableEnvelope && PortableSettings.portableV2ByKey.containsKey(key)) {
                when (val res = validatePortableV2Value(raw, key)) {
                    is ValidationResult.Valid -> {
                        out[key] = res.kotlinValue
                        applied.add(key)
                    }
                    ValidationResult.WrongKind -> skipped[key] = SkipReason.WRONG_KIND
                    ValidationResult.Malformed -> skipped[key] = SkipReason.MALFORMED
                }
                continue
            }

            skipped[key] = SkipReason.UNKNOWN_KEY
        }

        return DecodeOutcome(
            values = out,
            report = FieldReport(applied = applied, skipped = skipped, pending = emptySet()),
        )
    }

    // ── Domain Validation ───────────────────────────────────────────────────────────────────────

    private sealed interface ValidationResult {
        data class Valid(val kotlinValue: Any, val jsonValue: Any = kotlinValue) : ValidationResult
        data object WrongKind : ValidationResult
        data object Malformed : ValidationResult
    }

    private fun valResToJson(res: ValidationResult): Any? = (res as? ValidationResult.Valid)?.jsonValue

    private val ALLOWED_ZONE_MODES = setOf("auto", "percent", "bpm", "hrr")
    private val ALLOWED_LIFTING_UNITS = setOf("kilograms", "pounds")
    private val ALLOWED_PHASE_MODES = setOf("hapticAndPiezo", "hapticOnly", "quiet")
    private val ALLOWED_DIET_GOALS = setOf("lose", "maintain", "gain", "recomp")
    private val ALLOWED_DIET_STEERINGS = setOf("manual", "coached")
    private val ALLOWED_JOURNAL_GROUPS = setOf(
        "supplements", "nutrition", "lifestyle", "health", "behaviour", "other",
        "Supplements", "Nutrition", "Lifestyle", "Health", "Behaviour", "Other",
    )

    private fun validateBaseValue(raw: Any?, key: String, kind: Kind): ValidationResult {
        if (raw == null || raw === JSONObject.NULL) return ValidationResult.WrongKind
        val coerced = coerce(raw, kind) ?: return ValidationResult.WrongKind
        return when (key) {
            "profile.zoneMode" -> {
                val s = coerced as String
                if (s in ALLOWED_ZONE_MODES) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "profile.zonePercentEdges" -> {
                val s = coerced as String
                if (isValidPercentEdges(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "profile.zoneBpmEdges" -> {
                val s = coerced as String
                if (isValidBpmEdges(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "training.weightUnit" -> {
                val s = coerced as String
                if (s in ALLOWED_LIFTING_UNITS) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "workout.guidance.plan", "goals.bundle" -> {
                val s = coerced as String
                if (isValidJsonObjectString(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "workout.guidance.templates" -> {
                val s = coerced as String
                if (isValidJsonArrayString(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "energy.bmrFormulaLog" -> {
                val s = coerced as String
                if (isValidFormulaLog(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "profile.vo2maxManual", "profile.vo2maxManualWeightKg" -> {
                val d = coerced as Double
                if (d.isFinite() && d > 0.0) ValidationResult.Valid(d) else ValidationResult.Malformed
            }
            "profile.vo2maxManualDay" -> {
                val s = coerced as String
                if (isValidCivilDate(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "profile.activityLevelOverride" -> {
                val code = coerced as Int
                if (code in 0..5) ValidationResult.Valid(code) else ValidationResult.Malformed
            }
            else -> {
                if (coerced is Double && !coerced.isFinite()) ValidationResult.Malformed
                else ValidationResult.Valid(coerced)
            }
        }
    }

    private fun validatePortableV2Value(raw: Any?, key: String): ValidationResult {
        if (raw == null || raw === JSONObject.NULL) return ValidationResult.WrongKind
        return when (key) {
            "goose.sleepPlanner.wakeMinutes" -> {
                val m = coerceInt(raw) ?: return ValidationResult.WrongKind
                if (m in 0 until SmartAlarmStore.MINUTES_PER_DAY) ValidationResult.Valid(m) else ValidationResult.Malformed
            }
            "goose.sleepPlanner.targetPercent" -> {
                val pct = coerceInt(raw) ?: return ValidationResult.WrongKind
                if (pct == 70 || pct == 85 || pct == 100) ValidationResult.Valid(pct) else ValidationResult.Malformed
            }
            "alarm.weekdays" -> {
                val elems: List<Any?> = when (raw) {
                    is JSONArray -> (0 until raw.length()).map { raw.opt(it) }
                    is Collection<*> -> raw.toList()
                    else -> return ValidationResult.WrongKind
                }
                val days = ArrayList<Int>(elems.size)
                for (e in elems) {
                    val day = coerceInt(e) ?: return ValidationResult.WrongKind
                    if (day !in Calendar.SUNDAY..Calendar.SATURDAY) return ValidationResult.Malformed
                    days.add(day)
                }
                val sorted = days.distinct().sorted()
                ValidationResult.Valid(sorted, JSONArray(sorted))
            }
            "targetOverrides" -> {
                val entries: Map<*, *> = when (raw) {
                    is JSONObject -> raw.keys().asSequence().associateWith { k -> raw.opt(k) }
                    is Map<*, *> -> raw
                    else -> return ValidationResult.WrongKind
                }
                val cleaned = LinkedHashMap<String, Int>()
                val jsonMap = JSONObject()
                for ((k, v) in entries.entries.sortedBy { it.key.toString() }) {
                    val keyStr = k as? String ?: k?.toString() ?: return ValidationResult.WrongKind
                    val minute = coerceInt(v) ?: return ValidationResult.WrongKind
                    val day = keyStr.toIntOrNull()
                    if (day == null || day.toString() != keyStr ||
                        day !in Calendar.SUNDAY..Calendar.SATURDAY ||
                        minute !in 0 until SmartAlarmStore.MINUTES_PER_DAY
                    ) {
                        return ValidationResult.Malformed
                    }
                    cleaned[keyStr] = minute
                    jsonMap.put(keyStr, minute)
                }
                ValidationResult.Valid(cleaned, jsonMap)
            }
            "food.plan" -> {
                val s = raw as? String ?: return ValidationResult.WrongKind
                if (isValidDietPlanJson(s)) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "goose.food.planBurnKcal" -> {
                val d = (raw as? Number)?.toDouble() ?: return ValidationResult.WrongKind
                if (d.isFinite() && d > 0.0) ValidationResult.Valid(d) else ValidationResult.Malformed
            }
            "goose.prefs.phase_output_mode" -> {
                val s = raw as? String ?: return ValidationResult.WrongKind
                if (s in ALLOWED_PHASE_MODES) ValidationResult.Valid(s) else ValidationResult.Malformed
            }
            "journal.catalogue" -> {
                val obj: JSONObject = when (raw) {
                    is JSONObject -> raw
                    is Map<*, *> -> runCatching { JSONObject(raw) }.getOrNull() ?: return ValidationResult.WrongKind
                    else -> return ValidationResult.WrongKind
                }
                val normalized = normalizePortableJournalCatalogue(obj) ?: return ValidationResult.Malformed
                ValidationResult.Valid(normalized.first, normalized.second)
            }
            "goose.prefs.pure_oled",
            "goose.prefs.high_contrast",
            "goose.prefs.mono_tint",
            "goose.prefs.piezo_sound",
            "goose.prefs.piezo_haptics",
            "goose.prefs.hide_dose_names",
            "goose.prefs.tabular_numerals" -> {
                val b = raw as? Boolean ?: return ValidationResult.WrongKind
                ValidationResult.Valid(b)
            }
            else -> ValidationResult.Malformed
        }
    }

    data class PortableJournalEntry(
        val canonical: String,
        val displayName: String?,
        val kind: String,
        val unit: String?,
        val group: String,
        val sortIndex: Int,
        val custom: Boolean,
        val hidden: Boolean,
        val aliases: List<String>,
    )

    data class PortableJournalCatalogue(
        val version: Int,
        val entries: List<PortableJournalEntry>,
    )

    internal fun normalizePortableJournalCatalogue(obj: JSONObject): Pair<PortableJournalCatalogue, JSONObject>? {
        val version = coerceInt(obj.opt("version")) ?: return null
        if (version != 2) return null
        val entriesArr = obj.opt("entries") as? JSONArray ?: return null
        val seen = HashSet<String>()
        val entries = ArrayList<PortableJournalEntry>(entriesArr.length())
        val outArr = JSONArray()

        for (i in 0 until entriesArr.length()) {
            val item = entriesArr.opt(i) as? JSONObject ?: return null
            val canonicalRaw = item.opt("canonical") as? String ?: return null
            val canonical = canonicalRaw.trim()
            val normKey = normalizeJournalIdentity(canonical)
            if (normKey.isEmpty() || !seen.add(normKey)) return null

            val kind = item.opt("kind") as? String ?: return null
            if (kind != "bool" && kind != "numeric") return null
            val custom = item.opt("custom") as? Boolean ?: return null
            val hidden = item.opt("hidden") as? Boolean ?: return null

            val unitRaw = when {
                item.has("unit") && !item.isNull("unit") -> item.opt("unit")
                item.has("unitLabel") && !item.isNull("unitLabel") -> item.opt("unitLabel")
                else -> null
            }
            val unit: String? = if (unitRaw != null) {
                val s = (unitRaw as? String)?.trim() ?: return null
                if (s.isNotEmpty()) {
                    if (kind != "numeric") return null
                    s
                } else null
            } else null

            val group: String = if (item.has("group") && !item.isNull("group")) {
                val g = item.opt("group") as? String ?: return null
                if (g !in ALLOWED_JOURNAL_GROUPS) return null
                g.lowercase()
            } else "other"

            val sortIndex: Int = if (item.has("sortIndex") && !item.isNull("sortIndex")) {
                coerceInt(item.opt("sortIndex")) ?: return null
            } else i

            val displayName: String? = if (item.has("displayName") && !item.isNull("displayName")) {
                val d = (item.opt("displayName") as? String)?.trim() ?: return null
                d.ifEmpty { null }
            } else null

            val aliases = ArrayList<String>()
            if (item.has("aliases") && !item.isNull("aliases")) {
                val aArr = item.opt("aliases") as? JSONArray ?: return null
                for (j in 0 until aArr.length()) {
                    val alias = (aArr.opt(j) as? String)?.trim() ?: return null
                    if (normalizeJournalIdentity(alias).isEmpty()) return null
                    aliases.add(alias)
                }
            }

            entries.add(
                PortableJournalEntry(
                    canonical = canonical,
                    displayName = displayName,
                    kind = kind,
                    unit = unit,
                    group = group,
                    sortIndex = sortIndex,
                    custom = custom,
                    hidden = hidden,
                    aliases = aliases,
                ),
            )
            val rowJson = JSONObject()
                .put("canonical", canonical)
                .put("kind", kind)
                .put("group", group)
                .put("sortIndex", sortIndex)
                .put("custom", custom)
                .put("hidden", hidden)
                .put("aliases", JSONArray(aliases))
            if (unit != null) rowJson.put("unit", unit)
            if (displayName != null) rowJson.put("displayName", displayName)
            outArr.put(rowJson)
        }

        val canonicalJson = JSONObject()
            .put("version", 2)
            .put("entries", outArr)
        return PortableJournalCatalogue(version = 2, entries = entries) to canonicalJson
    }

    internal fun normalizeJournalIdentity(raw: String): String = buildString {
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
    }.trim().lowercase()

    private fun isValidPercentEdges(text: String): Boolean {
        val parts = text.split(',')
        if (parts.size != 5) return false
        var prev = 0.0
        for (part in parts) {
            val v = part.trim().toDoubleOrNull() ?: return false
            if (!v.isFinite() || v <= prev || v > 100.0) return false
            prev = v
        }
        return true
    }

    private fun isValidBpmEdges(text: String): Boolean {
        val parts = text.split(',')
        if (parts.size != 5) return false
        var prev = 29
        for (part in parts) {
            val v = part.trim().toIntOrNull() ?: return false
            if (v <= prev || v !in 30..250) return false
            prev = v
        }
        return true
    }

    private fun isValidJsonObjectString(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("{") && runCatching { JSONObject(t) }.isSuccess
    }

    private fun isValidJsonArrayString(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("[") && runCatching { JSONArray(t) }.isSuccess
    }

    private fun isValidFormulaLog(text: String): Boolean {
        if (text.isEmpty()) return true
        return isValidJsonArrayString(text) || isValidJsonObjectString(text)
    }

    private fun isValidCivilDate(text: String): Boolean {
        if (text.length != 10) return false
        val parsed = runCatching { LocalDate.parse(text) }.getOrNull() ?: return false
        return parsed.year in 1900..2200 && parsed.toString() == text
    }

    private fun isValidDietPlanJson(text: String): Boolean {
        if (!isValidJsonObjectString(text)) return false
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return false
        val goal = obj.opt("goal") as? String ?: return false
        if (goal !in ALLOWED_DIET_GOALS) return false
        val startDay = obj.opt("startDay") as? String ?: return false
        if (!isValidCivilDate(startDay)) return false
        val startWeight = (obj.opt("startWeightKg") as? Number)?.toDouble() ?: return false
        if (!startWeight.isFinite() || startWeight <= 0.0) return false
        if (obj.has("steering") && !obj.isNull("steering")) {
            val steering = obj.opt("steering") as? String ?: return false
            if (steering !in ALLOWED_DIET_STEERINGS) return false
        }
        return CoreDietPlan.Plan.parse(text) != null
    }

    private fun coerceInt(value: Any?): Int? {
        val n = value as? Number ?: return null
        val d = n.toDouble()
        if (!d.isFinite() || truncate(d) != d || d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble()) {
            return null
        }
        return d.toInt()
    }

    private fun coerce(value: Any?, kind: Kind): Any? = when (kind) {
        Kind.STRING -> value as? String
        Kind.INT -> coerceInt(value)
        Kind.DOUBLE -> (value as? Number)?.toDouble()
    }
}

/**
 * The SharedPreferences boundary for [BackupSettingsCodec]: snapshots all 28 base v1 and 15 portable v2
 * settings set on this device, retains unsupported valid cross-platform payloads for lossless re-export,
 * and applies incoming backups atomically with per-field [BackupSettingsCodec.FieldReport] reporting.
 */
object BackupSettingsBridge {

    private const val JOURNAL_CATALOG_V2_PREF = "noop.journalCatalogV2"
    private const val FORMULA_LOG_PREF = "energy.bmrFormulaLog"
    private const val PHASE_OUTPUT_MODE_PREF = "goose.prefs.phase_output_mode"
    private const val PLAN_BURN_BITS_PREF = "goose.food.planBurnKcal.bits"
    private const val VIBRATION_PREF = "goose.vibration"
    private const val WIND_DOWN_PREFS = "noop_wind_down"
    private const val WIND_DOWN_TIER_KEY = "windDown.tierPercent"
    private const val DOSE_LOOP_PREFS = "noop_dose_loop"
    private const val DOSE_LOOP_HIDE_NAMES_KEY = "hideNamesOnLockScreen"
    private const val DOSE_LOOP_REWORD_KEY = "rewordShowing"
    private const val RETAINED_BASE_PREF = "goose.portable.retained.base.v2"

    /** Base v1 keys retained on Android when valid so `Swift -> Android -> Swift` round-trips losslessly (`DC-DUR-031..036, 038..042`). */
    private val RETAINED_BASE_KEYS: Set<String> = linkedSetOf(
        "profile.zoneMode",
        "profile.zonePercentEdges",
        "profile.zoneBpmEdges",
        "training.weightUnit",
        "workout.guidance.plan",
        "workout.guidance.templates",
        "profile.vo2maxManual",
        "profile.vo2maxManualDay",
        "profile.vo2maxManualWeightKg",
        "profile.activityLevelOverride",
        "goals.bundle",
    )

    private val PROJECTED_BASE_KEYS: Set<String> = linkedSetOf(
        "profile.age",
        "profile.sex",
        "profile.weightKg",
        "profile.heightCm",
        "profile.waistCm",
        "profile.hrMax",
        "profile.hrZoneThresholds",
        "units.system",
        "units.distance",
        "units.temperature",
        "units.skinTempDisplay",
        "effort.scale",
        "dayCycle.mode",
        "sleep.stagerMethod",
        "today.hostedCards",
        "journal.customBehaviors",
        "energy.bmrFormulaLog",
    )

    private val PROJECTED_PORTABLE_V2_KEYS: Set<String> = linkedSetOf(
        "goose.sleepPlanner.wakeMinutes",
        "goose.sleepPlanner.targetPercent",
        "alarm.weekdays",
        "targetOverrides",
        "food.plan",
        "goose.food.planBurnKcal",
        "goose.prefs.phase_output_mode",
        "journal.catalogue",
        "goose.prefs.pure_oled",
        "goose.prefs.high_contrast",
        "goose.prefs.mono_tint",
        "goose.prefs.piezo_sound",
        "goose.prefs.piezo_haptics",
        "goose.prefs.hide_dose_names",
        "goose.prefs.tabular_numerals",
    )

    init {
        BackupSettingsCodec.PortableSettings.verifyBindingKeys(
            PROJECTED_BASE_KEYS + RETAINED_BASE_KEYS + PROJECTED_PORTABLE_V2_KEYS,
        )
    }

    /** Exposes binding verification for negative-control tests (`DC-DUR-017`). */
    fun verifyBindings(boundKeys: Set<String> = PROJECTED_BASE_KEYS + RETAINED_BASE_KEYS + PROJECTED_PORTABLE_V2_KEYS) {
        BackupSettingsCodec.PortableSettings.verifyBindingKeys(boundKeys)
    }

    /** Snapshots all user-set base v1 (28) and portable v2 (15) settings on this device as `settings.json`, or `null`. */
    fun snapshotJson(context: Context, includeJournal: Boolean): String? {
        val values = LinkedHashMap<String, Any?>()
        val noop = NoopPrefs.of(context)

        // 1. Retained cross-platform base payloads (`DC-DUR-031..036, 038..042`).
        val retainedBase = readRetainedBaseMap(noop)
        values.putAll(retainedBase)

        // 2. Projected base v1 settings.
        values.putAll(ProfileStore.from(context).backupSnapshot())
        if (noop.contains(NoopPrefs.KEY_UNIT_SYSTEM)) {
            noop.getString(NoopPrefs.KEY_UNIT_SYSTEM, null)?.let { values["units.system"] = it }
        }
        if (noop.contains(NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM)) {
            noop.getString(NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM, null)?.let { values["units.distance"] = it }
        }
        if (noop.contains(NoopPrefs.KEY_TEMPERATURE_UNIT)) {
            noop.getString(NoopPrefs.KEY_TEMPERATURE_UNIT, null)?.let { values["units.temperature"] = it }
        }
        if (noop.contains(NoopPrefs.KEY_SKIN_TEMP_DISPLAY)) {
            noop.getString(NoopPrefs.KEY_SKIN_TEMP_DISPLAY, null)?.let { values["units.skinTempDisplay"] = it }
        }
        if (noop.contains(UnitPrefs.KEY_EFFORT_SCALE)) {
            noop.getString(UnitPrefs.KEY_EFFORT_SCALE, null)?.let { values["effort.scale"] = it }
        }
        if (noop.contains(NoopPrefs.KEY_DAY_CYCLE_MODE)) {
            noop.getString(NoopPrefs.KEY_DAY_CYCLE_MODE, null)?.let { values["dayCycle.mode"] = it }
        }
        if (noop.contains("today.hostedCards")) {
            noop.getString("today.hostedCards", null)?.let { values["today.hostedCards"] = it }
        }
        if (noop.contains(FORMULA_LOG_PREF)) {
            noop.getString(FORMULA_LOG_PREF, null)?.let { values["energy.bmrFormulaLog"] = it }
        }

        val (catalogItems, hadExplicitCatalog) = readCatalogItemsSideEffectFree(context, noop, includeJournal)
        val customNames = catalogItems.filter { it.custom }.map { it.canonical }.filter { it.isNotEmpty() }
        if (customNames.isNotEmpty()) {
            values["journal.customBehaviors"] = customNames.joinToString("\n")
        }
        values["sleep.stagerMethod"] = PuffinExperiment.from(context).sleepStagerMethod

        // 3. Optional portable v2 bindings (`DC-DUR-043..057`).
        val smartAlarm = SmartAlarmStore.from(context)
        smartAlarm.exportPortableWakeMinutes()?.let { values["goose.sleepPlanner.wakeMinutes"] = it }
        smartAlarm.exportPortableWeekdays()?.let { values["alarm.weekdays"] = it }
        smartAlarm.exportPortableTargetOverrides()?.let { overrides ->
            values["targetOverrides"] = overrides.entries.associate { (d, m) -> d.toString() to m }
        }

        val windDownPrefs = context.getSharedPreferences(WIND_DOWN_PREFS, Context.MODE_PRIVATE)
        if (windDownPrefs.contains(WIND_DOWN_TIER_KEY)) {
            val tier = windDownPrefs.getInt(WIND_DOWN_TIER_KEY, -1)
            if (tier == 70 || tier == 85 || tier == 100) {
                values["goose.sleepPlanner.targetPercent"] = tier
            }
        }

        if (noop.contains(CoreDietPlan.KEY)) {
            noop.getString(CoreDietPlan.KEY, null)?.let { values["food.plan"] = it }
        }
        if (noop.contains(PLAN_BURN_BITS_PREF)) {
            val burn = Double.fromBits(noop.getLong(PLAN_BURN_BITS_PREF, 0L))
            if (burn.isFinite() && burn > 0.0) {
                values["goose.food.planBurnKcal"] = burn
            }
        }
        if (noop.contains(PHASE_OUTPUT_MODE_PREF)) {
            noop.getString(PHASE_OUTPUT_MODE_PREF, null)?.let { values["goose.prefs.phase_output_mode"] = it }
        }
        if (hadExplicitCatalog || customNames.isNotEmpty()) {
            buildPortableJournalCatalogueJson(catalogItems)?.let { values["journal.catalogue"] = it }
        }
        if (noop.contains(NoopPrefs.KEY_PURE_OLED)) {
            values["goose.prefs.pure_oled"] = noop.getBoolean(NoopPrefs.KEY_PURE_OLED, false)
        }
        if (noop.contains(NoopPrefs.KEY_HIGH_CONTRAST)) {
            values["goose.prefs.high_contrast"] = noop.getBoolean(NoopPrefs.KEY_HIGH_CONTRAST, false)
        }
        if (noop.contains(NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT)) {
            values["goose.prefs.mono_tint"] = noop.getBoolean(NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT, false)
        }
        if (noop.contains(NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED)) {
            values["goose.prefs.piezo_sound"] = noop.getBoolean(NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED, true)
        }
        if (noop.contains(VIBRATION_PREF)) {
            values["goose.prefs.piezo_haptics"] = noop.getBoolean(VIBRATION_PREF, true)
        }
        val doseLoopPrefs = context.applicationContext.getSharedPreferences(DOSE_LOOP_PREFS, Context.MODE_PRIVATE)
        if (doseLoopPrefs.contains(DOSE_LOOP_HIDE_NAMES_KEY)) {
            values["goose.prefs.hide_dose_names"] = doseLoopPrefs.getBoolean(DOSE_LOOP_HIDE_NAMES_KEY, true)
        }
        if (noop.contains(NoopPrefs.KEY_NUMERAL_STYLE)) {
            values["goose.prefs.tabular_numerals"] =
                noop.getString(NoopPrefs.KEY_NUMERAL_STYLE, NoopPrefs.NUMERAL_STYLE_DOT_MATRIX) == NoopPrefs.NUMERAL_STYLE_TABULAR
        }

        return BackupSettingsCodec.encode(values)
    }

    /**
     * Applies a restored `settings.json` payload after database commit, returning a structured
     * [BackupSettingsCodec.FieldReport] (`DC-DUR-018`).
     *
     * Absent, unknown, wrong-kind, malformed, and missing-member inputs leave destination settings
     * untouched. Alarm schedule fields never enable or arm any OS/strap alarm (`R2`, `DC-DUR-043..046`).
     */
    fun apply(context: Context, json: String?): BackupSettingsCodec.FieldReport {
        val decoded = BackupSettingsCodec.decodeWithReport(json)
        val values = decoded.values
        if (values.isEmpty()) return decoded.report

        val applied = LinkedHashSet<String>()
        val skipped = LinkedHashMap(decoded.report.skipped)
        val pending = LinkedHashSet<String>()

        // 1. ProfileStore base keys (exact birthday preserved when `!birthDateIsWorkedOut`).
        val profileKeys = listOf(
            "profile.age", "profile.sex", "profile.weightKg",
            "profile.heightCm", "profile.waistCm", "profile.hrMax", "profile.hrZoneThresholds",
        )
        if (profileKeys.any { values.containsKey(it) }) {
            ProfileStore.from(context).applyBackup(values)
            flushSharedPreferencesToDisk(context.getSharedPreferences(ProfileStore.PREFS, Context.MODE_PRIVATE))
            for (k in profileKeys) {
                if (values.containsKey(k)) applied.add(k)
            }
        }

        // 2. Sleep stager method (`PuffinExperiment`).
        (values["sleep.stagerMethod"] as? String)?.let { method ->
            PuffinExperiment.from(context).sleepStagerMethod = PuffinExperiment.storedSleepMethod(method)
            flushSharedPreferencesToDisk(context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE))
            applied.add("sleep.stagerMethod")
        }

        // 3. NoopPrefs projected base keys + retained unsupported base payloads + portable v2 NoopPrefs keys.
        val noop = NoopPrefs.of(context)
        val editor = noop.edit()
        var noopDirty = false

        fun putNoopString(canonical: String, prefKey: String, clearOnEmpty: Boolean = false) {
            val raw = values[canonical] as? String ?: return
            if (clearOnEmpty && raw.isEmpty()) editor.remove(prefKey) else editor.putString(prefKey, raw)
            noopDirty = true
            applied.add(canonical)
        }

        putNoopString("units.system", NoopPrefs.KEY_UNIT_SYSTEM)
        putNoopString("units.distance", NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM)
        putNoopString("units.temperature", NoopPrefs.KEY_TEMPERATURE_UNIT, clearOnEmpty = true)
        putNoopString("units.skinTempDisplay", NoopPrefs.KEY_SKIN_TEMP_DISPLAY, clearOnEmpty = true)
        putNoopString("effort.scale", UnitPrefs.KEY_EFFORT_SCALE)
        putNoopString("dayCycle.mode", NoopPrefs.KEY_DAY_CYCLE_MODE)
        putNoopString("today.hostedCards", "today.hostedCards")
        putNoopString("energy.bmrFormulaLog", FORMULA_LOG_PREF)

        // Retain cross-platform base payloads (`DC-DUR-031..036, 038..042`) without losing previously retained siblings.
        val retainedUpdates = RETAINED_BASE_KEYS.filter { values.containsKey(it) }
        if (retainedUpdates.isNotEmpty()) {
            val mergedRetained = LinkedHashMap(readRetainedBaseMap(noop))
            for (k in retainedUpdates) {
                values[k]?.let {
                    mergedRetained[k] = it
                    applied.add(k)
                }
            }
            editor.putString(RETAINED_BASE_PREF, encodeRetainedBaseMap(mergedRetained))
            noopDirty = true
        }

        // Portable v2 NoopPrefs bindings (`DC-DUR-047..049`, `051..055`, `057`).
        putNoopString("food.plan", CoreDietPlan.KEY)
        (values["goose.food.planBurnKcal"] as? Double)?.let { burn ->
            editor.putLong(PLAN_BURN_BITS_PREF, burn.toRawBits())
            noopDirty = true
            applied.add("goose.food.planBurnKcal")
        }
        putNoopString("goose.prefs.phase_output_mode", PHASE_OUTPUT_MODE_PREF)

        fun putNoopBool(canonical: String, prefKey: String) {
            val flag = values[canonical] as? Boolean ?: return
            editor.putBoolean(prefKey, flag)
            noopDirty = true
            applied.add(canonical)
        }
        putNoopBool("goose.prefs.pure_oled", NoopPrefs.KEY_PURE_OLED)
        putNoopBool("goose.prefs.high_contrast", NoopPrefs.KEY_HIGH_CONTRAST)
        putNoopBool("goose.prefs.mono_tint", NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT)
        putNoopBool("goose.prefs.piezo_sound", NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED)
        putNoopBool("goose.prefs.piezo_haptics", VIBRATION_PREF)
        (values["goose.prefs.tabular_numerals"] as? Boolean)?.let { tabular ->
            editor.putString(
                NoopPrefs.KEY_NUMERAL_STYLE,
                if (tabular) NoopPrefs.NUMERAL_STYLE_TABULAR else NoopPrefs.NUMERAL_STYLE_DOT_MATRIX,
            )
            noopDirty = true
            applied.add("goose.prefs.tabular_numerals")
        }

        if (noopDirty) {
            onDisk(editor)
        }

        // 4. SmartAlarmStore & WindDownStore portable v2 bindings — NEVER enable or arm an alarm (`DC-DUR-043..046`).
        val smartAlarm = SmartAlarmStore.from(context)
        (values["goose.sleepPlanner.wakeMinutes"] as? Int)?.let { minutes ->
            if (!smartAlarm.applyPortableWakeMinutes(minutes)) throw IOException("Failed to commit wakeMinutes")
            applied.add("goose.sleepPlanner.wakeMinutes")
        }
        @Suppress("UNCHECKED_CAST")
        (values["alarm.weekdays"] as? List<Int>)?.let { days ->
            if (!smartAlarm.applyPortableWeekdays(days)) throw IOException("Failed to commit alarm.weekdays")
            applied.add("alarm.weekdays")
        }
        @Suppress("UNCHECKED_CAST")
        (values["targetOverrides"] as? Map<String, Int>)?.let { rawMap ->
            val intMap = rawMap.entries.associate { (k, v) -> k.toInt() to v }
            if (!smartAlarm.applyPortableTargetOverrides(intMap)) throw IOException("Failed to commit targetOverrides")
            applied.add("targetOverrides")
        }
        (values["goose.sleepPlanner.targetPercent"] as? Int)?.let { tier ->
            val windEditor = context.getSharedPreferences(WIND_DOWN_PREFS, Context.MODE_PRIVATE).edit()
                .putInt(WIND_DOWN_TIER_KEY, tier)
            onDisk(windEditor)
            applied.add("goose.sleepPlanner.targetPercent")
        }

        // 5. Widget/notification privacy `goose.prefs.hide_dose_names` (`DC-DUR-056`).
        (values["goose.prefs.hide_dose_names"] as? Boolean)?.let { hideNames ->
            val dosePrefs = context.applicationContext.getSharedPreferences(DOSE_LOOP_PREFS, Context.MODE_PRIVATE)
            val changed = !dosePrefs.contains(DOSE_LOOP_HIDE_NAMES_KEY) ||
                dosePrefs.getBoolean(DOSE_LOOP_HIDE_NAMES_KEY, true) != hideNames
            val doseEdit = dosePrefs.edit().putBoolean(DOSE_LOOP_HIDE_NAMES_KEY, hideNames)
            if (changed) doseEdit.putBoolean(DOSE_LOOP_REWORD_KEY, true)
            onDisk(doseEdit)
            applied.add("goose.prefs.hide_dose_names")
        }

        // 6. Journal catalogue (`DC-DUR-050`) vs legacy `journal.customBehaviors` merge (`DC-DUR-020`).
        val typedCatalogue = values["journal.catalogue"] as? BackupSettingsCodec.PortableJournalCatalogue
        if (typedCatalogue != null) {
            applyPortableJournalCatalogue(context, typedCatalogue)
            applied.add("journal.catalogue")
            if (values.containsKey("journal.customBehaviors")) {
                // Typed v2 catalogue supersedes legacy names-only list without error or data loss.
                applied.add("journal.customBehaviors")
            }
        } else {
            (values["journal.customBehaviors"] as? String)?.let { joined ->
                mergeLegacyCustomBehaviours(context, joined)
                applied.add("journal.customBehaviors")
            }
        }

        return BackupSettingsCodec.FieldReport(
            applied = applied,
            skipped = skipped,
            pending = pending,
        )
    }

    /**
     * Applies versioned portable v2 `journal.catalogue` entries, preserving numeric units, groups,
     * custom flags, and hidden flags (`DC-DUR-050`).
     */
    private fun applyPortableJournalCatalogue(
        context: Context,
        catalogue: BackupSettingsCodec.PortableJournalCatalogue,
    ) {
        val items = catalogue.entries.map { entry ->
            val groupName = entry.group.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            JournalCatalogItem(
                canonical = entry.canonical,
                displayName = entry.displayName,
                kind = if (entry.kind == "numeric") JournalKind.Numeric(entry.unit) else JournalKind.Bool,
                group = JournalGroup.fromKey(groupName),
                sortIndex = entry.sortIndex,
                hidden = entry.hidden,
                custom = entry.custom,
                aliases = entry.aliases,
            )
        }
        saveJournalCatalogItems(context, items)
        // Ensure synchronous persistence of the updated catalog blob before process restart.
        val noop = NoopPrefs.of(context)
        val currentBlob = noop.getString(JOURNAL_CATALOG_V2_PREF, null) ?: encodeJournalCatalog(items)
        onDisk(noop.edit().putString(JOURNAL_CATALOG_V2_PREF, currentBlob))
    }

    /**
     * Merges legacy newline-joined `journal.customBehaviors` by canonical identity without deleting
     * existing hidden or numeric definitions (`DC-DUR-020`).
     */
    private fun mergeLegacyCustomBehaviours(context: Context, joined: String) {
        val existing = loadJournalCatalogItems(context).toMutableList()
        val knownKeys = HashSet<String>()
        for (item in existing) {
            knownKeys.add(normJournalKey(item.canonical))
            for (alias in item.aliases) knownKeys.add(normJournalKey(alias))
        }
        var nextSortIndex = (existing.maxOfOrNull { it.sortIndex } ?: -1) + 1
        for (line in joined.split('\n')) {
            val trimmed = line.trim()
            val key = normJournalKey(trimmed)
            if (trimmed.isEmpty() || key.isEmpty() || !knownKeys.add(key)) continue
            existing.add(
                JournalCatalogItem(
                    canonical = trimmed,
                    displayName = null,
                    kind = JournalKind.Bool,
                    group = JournalGroup.Other,
                    sortIndex = nextSortIndex++,
                    hidden = false,
                    custom = true,
                ),
            )
        }
        saveJournalCatalogItems(context, existing)
        val noop = NoopPrefs.of(context)
        val currentBlob = noop.getString(JOURNAL_CATALOG_V2_PREF, null) ?: encodeJournalCatalog(existing)
        onDisk(noop.edit().putString(JOURNAL_CATALOG_V2_PREF, currentBlob))
    }

    private const val JOURNAL_LEGACY_CUSTOM_PREF = "noop.journalCustomQuestions"
    private const val JOURNAL_LEGACY_HIDDEN_PREF = "noop.journalHiddenQuestions"

    /**
     * Reads stored journal catalog definitions without mutating `NoopPrefs` during a read-only snapshot query.
     */
    private fun readCatalogItemsSideEffectFree(
        context: Context,
        noop: android.content.SharedPreferences,
        includeJournal: Boolean,
    ): Pair<List<JournalCatalogItem>, Boolean> {
        val hasV2 = noop.contains(JOURNAL_CATALOG_V2_PREF)
        val hasLegacyCustom = noop.contains(JOURNAL_LEGACY_CUSTOM_PREF)
        val hasLegacyHidden = noop.contains(JOURNAL_LEGACY_HIDDEN_PREF)
        val prefsItems: List<JournalCatalogItem> = when {
            hasV2 -> decodeJournalCatalog(noop.getString(JOURNAL_CATALOG_V2_PREF, "") ?: "")
            hasLegacyCustom || hasLegacyHidden -> {
                val custom = noop.getString(JOURNAL_LEGACY_CUSTOM_PREF, "")
                    .orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                val hidden = noop.getString(JOURNAL_LEGACY_HIDDEN_PREF, "")
                    .orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                migrateLegacyJournalCatalog(custom, hidden)
            }
            else -> emptyList()
        }
        val appContext = context.applicationContext ?: context
        // Even a read through openOrNull can perform the first schema upgrade.
        if (!includeJournal || NoopApplication.writerAdmissionOrNull(appContext)?.isStartupBarrierOpen == false) {
            return prefsItems to (hasV2 || hasLegacyCustom || hasLegacyHidden)
        }
        val storedRows = runCatching {
            BiohackStoreProvider.openOrNull(appContext, "backup snapshot")?.listCustomBehaviours()
        }.getOrNull().orEmpty()
        if (storedRows.isEmpty()) {
            return prefsItems to (hasV2 || hasLegacyCustom || hasLegacyHidden)
        }
        val storedItems = storedRows.map(::journalItemOf)
        val storedKeys = storedItems.map { normJournalKey(it.canonical) }.toSet()
        val merged = (prefsItems.filterNot { it.custom || normJournalKey(it.canonical) in storedKeys } + storedItems)
            .sortedBy { it.sortIndex }
        return merged to true
    }

    private fun buildPortableJournalCatalogueJson(items: List<JournalCatalogItem>): JSONObject? {
        val entries = JSONArray()
        val seen = HashSet<String>()
        for (item in items) {
            val norm = normJournalKey(item.canonical)
            if (norm.isEmpty() || !seen.add(norm)) continue
            val row = JSONObject()
                .put("canonical", item.canonical.trim())
                .put("kind", if (item.kind.isNumeric) "numeric" else "bool")
                .put("group", item.group.name.lowercase())
                .put("sortIndex", item.sortIndex)
                .put("custom", item.custom)
                .put("hidden", item.hidden)
                .put("aliases", JSONArray(item.aliases))
            item.kind.unitLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { row.put("unit", it) }
            item.displayName?.trim()?.takeIf { it.isNotEmpty() }?.let { row.put("displayName", it) }
            entries.put(row)
        }
        return JSONObject()
            .put("version", 2)
            .put("entries", entries)
    }

    private fun readRetainedBaseMap(noop: android.content.SharedPreferences): Map<String, Any> {
        val raw = noop.getString(RETAINED_BASE_PREF, null) ?: return emptyMap()
        val decoded = BackupSettingsCodec.decode(raw)
        return decoded.filterKeys { it in RETAINED_BASE_KEYS }
    }

    private fun encodeRetainedBaseMap(values: Map<String, Any>): String {
        val obj = JSONObject()
        for (key in RETAINED_BASE_KEYS) {
            val v = values[key] ?: continue
            obj.put(key, v)
        }
        return obj.toString()
    }

    /** The app restarts right after a restore, so nothing may be on its way to the disk still. */
    private fun onDisk(editor: android.content.SharedPreferences.Editor) {
        if (!editor.commit()) throw IOException("The settings of the backup were not written.")
    }

    /**
     * Forces synchronous XML persistence for stores (`ProfileStore`, `PuffinExperiment`) whose property
     * setters call `apply()`, ensuring `shared_prefs/<name>.xml` reflects every in-memory key before return.
     */
    private fun flushSharedPreferencesToDisk(prefs: android.content.SharedPreferences) {
        val snapshot = prefs.all
        val editor = prefs.edit()
        for ((key, value) in snapshot) {
            @Suppress("UNCHECKED_CAST")
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value as Set<String>)
            }
        }
        onDisk(editor)
    }

    /**
     * Whitelisted non-PII `NoopPrefs` sidecar snapshot (`goose_prefs.json`) bundled inside
     * `.noopbak` archives alongside `goose_biohack.sqlite` and `defaults.plist`.
     */
    fun goosePrefsSnapshotJson(context: Context): String? {
        val noop = NoopPrefs.of(context)
        val raw = LinkedHashMap<String, Any?>()
        for ((key, kind) in GooseBackupPrefsCodec.WHITELIST) {
            if (!noop.contains(key)) continue
            when (kind) {
                GooseBackupPrefsCodec.Kind.BOOLEAN -> raw[key] = noop.getBoolean(key, false)
                GooseBackupPrefsCodec.Kind.INT -> raw[key] = noop.getInt(key, 0)
            }
        }
        return GooseBackupPrefsCodec.encode(raw)
    }

    /** Applies a restored `goose_prefs.json` sidecar after a verified `.noopbak` DB restore. */
    fun applyGoosePrefs(context: Context, json: String) {
        val decoded = GooseBackupPrefsCodec.decode(json)
        if (decoded.isEmpty()) return
        val editor = NoopPrefs.of(context).edit()
        for ((key, value) in decoded) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
            }
        }
        onDisk(editor)
    }
}

/**
 * Pure JVM codec for the whitelisted non-PII `goose_prefs.json` sidecar entry bundled into
 * `.noopbak` archives (`DC-DUR-021`, `DC-DUR-022`). Strictly excludes MAC addresses, strap serials,
 * permission grants, armed schedules, BLE write consent, sync anchors, locks, credentials, and tokens.
 */
object GooseBackupPrefsCodec {
    const val ENTRY_NAME = "goose_prefs.json"
    const val FIRST_IMPORT_STAMP_KEY = "goose.portablePrefs.firstImportStamped.v2"

    enum class Kind { BOOLEAN, INT }

    /** Exact 7 original boolean wire names (`DC-DUR-021`). Explicit `false` is preserved distinctly from absent. */
    val WHITELIST: Map<String, Kind> = linkedMapOf(
        NoopPrefs.KEY_BACKGROUND_CONNECTION to Kind.BOOLEAN,
        NoopPrefs.KEY_ILLNESS_WATCH to Kind.BOOLEAN,
        NoopPrefs.KEY_BATTERY_ALERTS to Kind.BOOLEAN,
        NoopPrefs.KEY_JOURNAL_REMINDER_ENABLED to Kind.BOOLEAN,
        NoopPrefs.KEY_CYCLE_TRACKING to Kind.BOOLEAN,
        NoopPrefs.KEY_SPO2_CANDIDATE_DISPLAY to Kind.BOOLEAN,
        NoopPrefs.KEY_STRUCTURED_EXPERIMENTS to Kind.BOOLEAN,
    )

    /** Explicit portable v2 extension allowlist (`DC-DUR-022`), matching Swift `GooseBackupPrefsCodec.portableExtensionAllowlist`. */
    val PORTABLE_EXTENSION_ALLOWLIST: Set<String> = linkedSetOf(
        "goose.sleepPlanner.wakeMinutes",
        "goose.sleepPlanner.targetPercent",
        "alarm.weekdays",
        "targetOverrides",
        "food.plan",
        "goose.food.planBurnKcal",
        "goose.prefs.phase_output_mode",
        "journal.catalogue",
        "goose.prefs.pure_oled",
        "goose.prefs.high_contrast",
        "goose.prefs.mono_tint",
        "goose.prefs.piezo_sound",
        "goose.prefs.piezo_haptics",
        "goose.prefs.hide_dose_names",
        "goose.prefs.tabular_numerals",
    )

    private val EXCLUDED_EXACT_KEYS: Set<String> = setOf(
        "alarm.enabled",
        "alarm.scheduledDeadlineMs",
        "alarm.scheduledWindowStartMs",
        "alarm.watchDeviceId",
        "alarm.lastFiredDeadlineMs",
        NoopPrefs.KEY_SMART_ALARM,
        "windDown.enabled",
        NoopPrefs.KEY_HISTORY_ACK,
        NoopPrefs.KEY_STRAP_SETTING_WRITES,
        NoopPrefs.KEY_FAST_HISTORY_SYNC,
        NoopPrefs.KEY_FAST_LINK_PHY,
        NoopPrefs.KEY_ACCEPTED_TERMS_VERSION,
        NoopPrefs.KEY_ACCEPTED_TERMS_AT,
        NoopPrefs.KEY_ONBOARDED,
        "goose.onboardingCompleted",
        "goose.consentVersion",
        "goose.appLock",
        NoopPrefs.KEY_RAW_DATA_DONATION_ENABLED,
        NoopPrefs.KEY_HC_AUTO_SYNC,
        NoopPrefs.KEY_HC_WRITEBACK,
        NoopPrefs.KEY_HC_CHANGES_TOKEN,
        NoopPrefs.KEY_HC_CHANGES_TOKEN_SCOPE,
        NoopPrefs.KEY_HC_HR_FRONTIER,
        NoopPrefs.KEY_LAST_DEVICE_ADDR,
        NoopPrefs.KEY_LAST_DEVICE_MODEL,
    )

    private val EXCLUDED_SUBSTRINGS: List<String> = listOf(
        "token",
        "credential",
        "apikey",
        "api_key",
        "secret",
        "password",
        "anchor",
        "cursor",
        "frontier",
        "applock",
        "app_lock",
        "consent",
        "acceptedterms",
        "historyack",
        "strapsettingwrites",
        "blegate",
        "peripheralid",
        "macaddress",
        "watchdevice",
        "scheduleddeadline",
        "scheduledwindow",
    )

    fun isExcludedFromPortableImport(key: String): Boolean {
        if (key in EXCLUDED_EXACT_KEYS) return true
        val lowered = key.lowercase()
        if (lowered.endsWith(".enabled") && ("alarm" in lowered || "winddown" in lowered || "schedule" in lowered)) {
            return true
        }
        return EXCLUDED_SUBSTRINGS.any { it in lowered }
    }

    fun isAllowedPortableKey(key: String): Boolean =
        !isExcludedFromPortableImport(key) && (WHITELIST.containsKey(key) || key in PORTABLE_EXTENSION_ALLOWLIST)

    fun encode(values: Map<String, Any?>): String? {
        val obj = JSONObject()
        for ((key, kind) in WHITELIST) {
            val value = values[key] ?: continue
            when (kind) {
                Kind.BOOLEAN -> (value as? Boolean)?.let { obj.put(key, it) }
                Kind.INT -> if (value is Number) obj.put(key, value.toInt())
            }
        }
        return if (obj.length() == 0) null else obj.toString()
    }

    fun decode(json: String): Map<String, Any> {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, Any>()
        for ((key, kind) in WHITELIST) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key)
            when (kind) {
                Kind.BOOLEAN -> (raw as? Boolean)?.let { out[key] = it }
                Kind.INT -> (raw as? Number)?.toInt()?.let { out[key] = it }
            }
        }
        return out
    }
}
