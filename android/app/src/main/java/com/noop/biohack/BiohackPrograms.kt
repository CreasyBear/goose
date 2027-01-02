package com.noop.biohack

import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.ScheduleStepKind
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

/**
 * Schema v6 records Android now persists in `goose_biohack.sqlite`, byte-compatible with Swift
 * `GooseBiohack.BiohackSchema` v6 and `BiohackJsonCodec` so the Swift Core (`biohack.programHorizon`,
 * `biohack.adherenceCalendar`, `biohack.programResponseRollup`) reads what Android writes and the reverse:
 *
 *  - [PkProgram] → `pk_programs` (Swift `ProgramRecord`): a Program Studio save, including an On/Off cycle and an
 *    N-of-1 trial, with its schedules linked by `programId`.
 *  - [CustomBehaviourRecord] → `pk_custom_behaviours` (Swift `CustomBehaviourRecord`): a wearer's own behaviour
 *    question, stored in SQLite rather than only in `SharedPreferences`.
 */
enum class ProgramKind { STACK, TITRATION, CYCLE, NOF1_TRIAL }

data class PkProgram(
    val id: String,
    val title: String,
    val kind: ProgramKind,
    val startDayIso: String,
    val endDayIso: String? = null,
    val stackRecipeId: String? = null,
    val trialId: String? = null,
    val cycleOnDays: Int? = null,
    val cycleOffDays: Int? = null,
    /** Blank when nobody said. It is never guessed: a guess would be written back as the program's zone. */
    val timezoneId: String = "",
    val active: Boolean = true,
    val notes: String = "",
    val createdAtEpochSec: Long = 0L,
    val updatedAtEpochSec: Long = 0L,
) {
    init {
        require(id.isNotBlank()) { "program id must not be blank" }
        require(title.isNotBlank()) { "program title must not be blank" }
        val start = runCatching { LocalDate.parse(startDayIso) }.getOrNull()
        require(start != null) { "startDayIso must be YYYY-MM-DD" }
        endDayIso?.let { end ->
            val e = runCatching { LocalDate.parse(end) }.getOrNull()
            require(e != null && !e.isBefore(start)) { "endDayIso must be valid YYYY-MM-DD >= startDayIso" }
        }
        require((cycleOnDays == null) == (cycleOffDays == null)) { "cycleOnDays and cycleOffDays are set together" }
        cycleOnDays?.let { require(it > 0) { "cycleOnDays must be > 0" } }
        cycleOffDays?.let { require(it >= 0) { "cycleOffDays must be >= 0" } }
    }
}

enum class BehaviourAnswerKind { TOGGLE, COUNT, TIME_OF_DAY }

/**
 * A custom behaviour question. Swift's keys (`id`, `title`, `prompt`, `answerKind`, `linkedConfounder`, `active`,
 * timestamps) are the contract; Android's catalogue extras (group, unit, order, aliases) ride in the same payload
 * under keys Swift ignores, so nothing about the wearer's question is lost on either platform.
 */
data class CustomBehaviourRecord(
    val id: String,
    val title: String,
    val prompt: String,
    val answerKind: BehaviourAnswerKind = BehaviourAnswerKind.TOGGLE,
    val linkedConfounder: String? = null,
    val active: Boolean = true,
    val createdAtEpochSec: Long = 0L,
    val updatedAtEpochSec: Long = 0L,
    val group: String? = null,
    val unit: String? = null,
    val sortIndex: Int = 0,
    val aliases: List<String> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "customBehaviour id must not be blank" }
        require(title.isNotBlank()) { "customBehaviour title must not be blank" }
        require(prompt.isNotBlank()) { "customBehaviour prompt must not be blank" }
    }

    companion object {
        /** The stable row id a behaviour's canonical prompt maps to, so re-saving never duplicates it. */
        fun idFor(prompt: String): String =
            "custom." + prompt.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "behaviour" }
    }
}

internal object BiohackProgramCodec {
    fun encodeProgram(p: PkProgram): String = JSONObject().apply {
        put("id", p.id)
        put("title", p.title)
        put("kind", p.kind.name)
        p.stackRecipeId?.let { put("stackRecipeId", it) }
        p.trialId?.let { put("trialId", it) }
        put("startDayIso", p.startDayIso)
        p.endDayIso?.let { put("endDayIso", it) }
        p.cycleOnDays?.let { put("cycleOnDays", it) }
        p.cycleOffDays?.let { put("cycleOffDays", it) }
        put("timezoneId", p.timezoneId)
        put("active", p.active)
        if (p.notes.isNotEmpty()) put("notes", p.notes)
        put(BiohackWireKeys.CREATED_AT, p.createdAtEpochSec)
        put(BiohackWireKeys.UPDATED_AT, p.updatedAtEpochSec)
    }.toString()

    fun decodeProgram(json: String): PkProgram {
        val o = JSONObject(json)
        fun optStr(key: String): String? = if (o.has(key) && !o.isNull(key)) o.optString(key, "").takeIf { it.isNotBlank() } else null
        fun optInt(key: String): Int? = if (o.has(key) && !o.isNull(key)) o.getInt(key) else null
        return PkProgram(
            id = o.getString("id"),
            title = o.getString("title"),
            kind = ProgramKind.valueOf(o.getString("kind")),
            startDayIso = o.getString("startDayIso"),
            endDayIso = optStr("endDayIso"),
            stackRecipeId = optStr("stackRecipeId"),
            trialId = optStr("trialId"),
            cycleOnDays = optInt("cycleOnDays"),
            cycleOffDays = optInt("cycleOffDays"),
            timezoneId = optStr("timezoneId").orEmpty(),
            active = o.optBoolean("active", true),
            notes = o.optString("notes", ""),
            createdAtEpochSec = o.optLong(BiohackWireKeys.CREATED_AT, 0L),
            updatedAtEpochSec = o.optLong(BiohackWireKeys.UPDATED_AT, 0L),
        )
    }

    fun encodeBehaviour(b: CustomBehaviourRecord): String = JSONObject().apply {
        put("id", b.id)
        put("title", b.title)
        put("prompt", b.prompt)
        put("answerKind", b.answerKind.name)
        b.linkedConfounder?.let { put("linkedConfounder", it) }
        put("active", b.active)
        put(BiohackWireKeys.CREATED_AT, b.createdAtEpochSec)
        put(BiohackWireKeys.UPDATED_AT, b.updatedAtEpochSec)
        b.group?.let { put("androidGroup", it) }
        b.unit?.let { put("androidUnit", it) }
        put("androidSortIndex", b.sortIndex)
        if (b.aliases.isNotEmpty()) put("androidAliases", JSONArray(b.aliases))
    }.toString()

    fun decodeBehaviour(json: String): CustomBehaviourRecord {
        val o = JSONObject(json)
        val aliasesArr = o.optJSONArray("androidAliases") ?: o.optJSONArray("aliases")
        val aliases = aliasesArr?.let { arr -> List(arr.length()) { arr.getString(it) } }.orEmpty()
        fun strOrNull(primary: String, fallback: String): String? =
            when {
                o.has(primary) && !o.isNull(primary) -> o.getString(primary)
                o.has(fallback) && !o.isNull(fallback) -> o.getString(fallback)
                else -> null
            }
        return CustomBehaviourRecord(
            id = o.getString("id"),
            title = o.getString("title"),
            prompt = o.getString("prompt"),
            answerKind = runCatching { BehaviourAnswerKind.valueOf(o.optString("answerKind", "TOGGLE")) }.getOrDefault(BehaviourAnswerKind.TOGGLE),
            linkedConfounder = if (o.has("linkedConfounder") && !o.isNull("linkedConfounder")) o.getString("linkedConfounder") else null,
            active = o.optBoolean("active", true),
            createdAtEpochSec = o.optLong(BiohackWireKeys.CREATED_AT, 0L),
            updatedAtEpochSec = o.optLong(BiohackWireKeys.UPDATED_AT, 0L),
            group = strOrNull("androidGroup", "group"),
            unit = strOrNull("androidUnit", "unit"),
            sortIndex = if (o.has("androidSortIndex")) o.optInt("androidSortIndex", 0) else o.optInt("sortIndex", 0),
            aliases = aliases,
        )
    }
}

/**
 * Saves a Program Studio schedule. One that names a program is saved with that program's row in one transaction, which
 * the core works out from the doses. A plain schedule is upserted alone.
 */
fun BiohackStore.saveStudioSchedule(schedule: DoseSchedule, zoneId: String = java.time.ZoneId.systemDefault().id) {
    val programId = schedule.programId ?: return upsertSchedule(schedule)
    saveProgramDraft(programId, listOf(schedule), zoneId)
}
