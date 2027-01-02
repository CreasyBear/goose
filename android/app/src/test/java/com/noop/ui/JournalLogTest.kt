package com.noop.ui

import com.noop.biohack.BiohackJsonCodec
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.BehavioursAdapter
import com.noop.domain.JournalCatalog
import com.noop.data.JournalEntry
import com.noop.readmodel.BehavioursRequest
import com.noop.readmodel.CheckInChange
import com.noop.readmodel.TrialCommand
import com.noop.readmodel.TrialsRequest
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure journal-logging helpers (JournalLog.kt). Mirrored by the macOS JournalLogicTests
 * so the two platforms merge catalogs and entries identically — question strings are opaque
 * exact-match keys to the effects engines on both sides.
 */
class JournalLogTest {

    private fun e(dev: String, day: String, q: String, yes: Boolean) =
        JournalEntry(deviceId = dev, day = day, question = q, answeredYes = yes)

    @Test
    fun nativeWinsOnCollision() {
        val imported = listOf(e("my-whoop", "2026-06-09", "Did you drink any alcohol?", false))
        val native = listOf(e("noop-journal", "2026-06-09", "Did you drink any alcohol?", true))
        val merged = mergeJournalEntries(imported, native)
        assertEquals(1, merged.size)
        assertEquals(true, merged[0].answeredYes)
        assertEquals("noop-journal", merged[0].deviceId)
    }

    /** An answer replaces the imported one. A daily note stands under it, once, however often it is read or saved again. */
    @Test
    fun anImportedDailyNoteStaysBesideTheOwnOne() {
        fun note(dev: String, words: String) = e(dev, "2026-06-09", DAILY_NOTE_CANONICAL, true).copy(notes = words)
        val imported = listOf(note("my-whoop", "Slept at the lake"))
        val merged = mergeJournalEntries(imported, listOf(note("noop-journal", "Long run")))
        assertEquals("Slept at the lake\nLong run", merged.single().notes)
        assertEquals(merged.single().notes, mergeJournalEntries(imported, merged).single().notes)
    }

    @Test
    fun disjointKeysUnionAndSort() {
        val imported = listOf(e("my-whoop", "2026-06-09", "B?", true))
        val native = listOf(
            e("noop-journal", "2026-06-10", "A?", false),
            e("noop-journal", "2026-06-09", "A?", true),
        )
        val merged = mergeJournalEntries(imported, native)
        assertEquals(3, merged.size)
        // Sorted day ASC then question ASC — matches the DAO/Swift read order.
        assertEquals(listOf("A?", "B?", "A?"), merged.map { it.question })
        assertEquals(listOf("2026-06-09", "2026-06-09", "2026-06-10"), merged.map { it.day })
    }

    @Test
    fun importedCasingWinsInCatalog() {
        val cat = JournalCatalog.resolve(listOf("DID YOU DRINK ANY ALCOHOL?"), emptyList()).map { it.canonical }
        assertEquals("DID YOU DRINK ANY ALCOHOL?", cat[0])
        // The starter alcohol question deduped case-insensitively: 9 starters survive + 1 imported.
        assertEquals(JournalCatalog.starterQuestions.size, cat.size)
    }

    @Test
    fun customsAppendAndBlanksDrop() {
        val saved = migrateLegacyJournalCatalog(listOf("  ", "Did you nap?", "did you NAP?"), emptyList())
        val cat = JournalCatalog.resolve(emptyList(), saved).map { it.canonical }
        assertEquals(JournalCatalog.starterQuestions, cat.take(JournalCatalog.starterQuestions.size))
        assertEquals("Did you nap?", cat.last())
        assertEquals(JournalCatalog.starterQuestions.size + 1, cat.size)
    }

    @Test
    fun hiddenQuestionsAreFilteredOutCaseInsensitively() {
        // Hide one starter (different casing) + one custom; both must drop from the merged catalog.
        val saved = migrateLegacyJournalCatalog(
            custom = listOf("Did you nap?"),
            hidden = listOf("did you drink any alcohol?", "DID YOU NAP?"),
        )
        val cat = JournalCatalog.resolve(emptyList(), saved).map { it.canonical }
        assertFalse(cat.any { it.equals("Did you drink any alcohol?", ignoreCase = true) })
        assertFalse(cat.any { it.equals("Did you nap?", ignoreCase = true) })
        // The other 9 starters survive.
        assertEquals(JournalCatalog.starterQuestions.size - 1, cat.size)
    }

    @Test
    fun importedMagnesiumWithTrailingWhitespaceDoesNotDoublePrompt() {
        // #224: a WHOOP export leaves a trailing newline / non-breaking space on the cell, so the
        // imported "Did you take magnesium?\n" must fold onto the starter, NOT add a second row.
        val cat = JournalCatalog.resolve(
            imported = listOf("Did you take magnesium?\n", "Did you take  magnesium?", "Did you take magnesium?\u00a0"),
            savedItems = emptyList(),
        ).map { it.canonical }
        assertEquals(1, cat.count { normJournalKey(it) == normJournalKey("Did you take magnesium?") })
        // No net growth — both imported variants dedupe against the starter.
        assertEquals(JournalCatalog.starterQuestions.size, cat.size)
    }

    @Test
    fun normaliseFoldsUnicodeWhitespaceAndNeverThrows() {
        // The key normaliser must (a) fold non-ASCII whitespace — non-breaking space U+00A0,
        // en-space U+2002 — onto the plain-space form, and (b) never throw. The previous
        // `Regex("(?U)\\s+")` did both on the desktop JVM but threw PatternSyntaxException on
        // Android's ICU regex engine, crashing the Insights screen (#224/#267).
        assertEquals("did you take magnesium?", normJournalKey("Did you take magnesium?\n"))
        assertEquals(normJournalKey("Did you take magnesium?"), normJournalKey("  Did you take magnesium? "))
    }

    @Test
    fun dailyNoteCanonicalHelperMatchesNormalizedVariantsOnly() {
        assertEquals("Daily note", DAILY_NOTE_CANONICAL)
        assertTrue(isDailyNoteQuestion("Daily note"))
        assertTrue(isDailyNoteQuestion("  DAILY\u00a0 note\n"))
        assertFalse(isDailyNoteQuestion("Daily notes"))
        assertFalse(isDailyNoteQuestion("Did you feel stressed?"))
    }

    /** DC-P3FBW-547 (DC-OWN-1350..1358): ordered IDs, denominator, 3-of-14 sample-person rule & dose-removal answer preservation. */
    @Test
    fun orderedIdsAndDenominatorMatchAcrossEmptyImportedHiddenDuplicateMagnesiumAndSamplePerson14thRule() {
        val zone = ZoneId.of("Australia/Perth")
        val dayIso = "2026-12-22"

        // 1. Empty store -> exact 13 starters, 0 answered.
        val emptyProj = BehavioursAdapter.projectBehavioursPure(
            BehavioursRequest(1L, "synthetic", 1L, 0L, dayIso, zone.id, true, emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
        )
        assertEquals(JournalCatalog.starterQuestions, emptyProj.orderedIds)
        assertEquals(13, emptyProj.total)
        assertEquals(0, emptyProj.answered)

        // 2. Imported uppercase casing & duplicate whitespace magnesium -> identical ordered IDs across Today & BehavioursAdapter.
        val imported = listOf("DID YOU DRINK ANY ALCOHOL?", "Did you\u00A0take  magnesium?\n")
        val todayOrdered = JournalCatalog.resolve(imported, emptyList()).map { it.canonical }
        val adapterOrdered = BehavioursAdapter.projectBehavioursPure(
            BehavioursRequest(1L, "synthetic", 1L, 0L, dayIso, zone.id, true, imported, emptyList(), emptyList(), emptyList(), emptyList()),
        ).orderedIds
        assertEquals(todayOrdered, adapterOrdered)
        assertEquals("DID YOU DRINK ANY ALCOHOL?", adapterOrdered.first())
        assertEquals(13, adapterOrdered.size)

        // 3. Hidden starter + custom item -> hidden excluded from denominator, custom appended once.
        val hiddenSaved = migrateLegacyJournalCatalog(custom = listOf("Cold plunge?"), hidden = listOf("did you use a sauna?"))
        val todayWithHidden = JournalCatalog.resolve(emptyList(), hiddenSaved).map { it.canonical }
        val adapterWithHidden = BehavioursAdapter.projectBehavioursPure(
            request = BehavioursRequest(
                1L, "synthetic", 1L, 0L, dayIso, zone.id, true,
                emptyList(), listOf("Cold plunge?"), emptyList(), emptyList(), emptyList(),
            ),
            hiddenKeys = setOf("did you use a sauna?"),
        )
        assertEquals(todayWithHidden, adapterWithHidden.orderedIds)
        assertEquals(13, adapterWithHidden.total)
        assertEquals(listOf("Did you use a sauna?"), adapterWithHidden.hiddenIds)

        // 4. sample-person.json 14th behaviour rule at 2026-12-22T21:00 Australia/Perth:
        // 13 starters + 3 ascending native noop-journal keys - 2 biological-day dose suppressions (caffeine + magnesium, no alcohol) = 14,
        // with 3 answered (including negative "No" = 0.0 on ordinal 14 "Late meal, after 20:00").
        fun perthEpoch(d: String, h: Int, m: Int) = ZonedDateTime.of(LocalDate.parse(d).atTime(h, m), zone).toEpochSecond()
        val sampleDoses = listOf(
            BehavioursAdapter.DoseIntakeFact("d_caf", "caffeine", 100.0, "mg", perthEpoch("2026-12-22", 7, 30)),
            BehavioursAdapter.DoseIntakeFact("d_mag", "magnesium_glycinate", 400.0, "mg", perthEpoch("2026-12-22", 20, 30)),
        )
        val derived = BehavioursAdapter.deriveDoseBehaviours(sampleDoses, dayIso, zone)
        assertEquals(listOf("caffeine", "magnesium"), derived.map { it.id })

        val sampleNativeKeys = listOf("Ate breakfast", "Daylight before noon", "Late meal, after 20:00")
        val storedAnswers = mapOf(
            BehavioursAdapter.normalizeKey("Ate breakfast") to 1.0,
            BehavioursAdapter.normalizeKey("Daylight before noon") to 1.0,
            BehavioursAdapter.normalizeKey("Late meal, after 20:00") to 0.0,
            // Pre-existing manual answer on magnesium preserved in store while suppressed by dose:
            BehavioursAdapter.normalizeKey("Did you take magnesium?") to 1.0,
        )
        val sampleProj = BehavioursAdapter.projectBehavioursPure(
            request = BehavioursRequest(
                generation = 1L,
                sessionId = "sample",
                sourceRevision = 1L,
                nowSec = perthEpoch("2026-12-22", 21, 0),
                dayISO = dayIso,
                zoneID = zone.id,
                union13 = true,
                importedKeys = emptyList(),
                storedKeys = emptyList(),
                nativeKeys = sampleNativeKeys,
                numericAnswers = emptyList(),
                doseIds = derived.map { it.id },
            ),
            answersByNormalizedKey = storedAnswers,
        )
        assertEquals(14, sampleProj.total)
        assertEquals(3, sampleProj.answered)
        assertEquals(
            listOf("Ate breakfast", "Daylight before noon", "Late meal, after 20:00"),
            sampleProj.orderedIds.takeLast(3),
        )
        assertEquals("Late meal, after 20:00", sampleProj.orderedIds[13])
        assertEquals(0.0, sampleProj.answers[13]!!, 1e-6)
        assertTrue("Alcohol has no matching dose and remains visible", "Did you drink any alcohol?" in sampleProj.orderedIds)

        // Removing/undoing the magnesium dose restores "Did you take magnesium?" AND its stored answer (4 of 15).
        val afterMagDoseRemoved = BehavioursAdapter.deriveDoseBehaviours(
            sampleDoses.filterNot { it.id == "d_mag" },
            dayIso,
            zone,
        )
        val restoredProj = BehavioursAdapter.projectBehavioursPure(
            request = BehavioursRequest(
                generation = 1L,
                sessionId = "sample",
                sourceRevision = 2L,
                nowSec = perthEpoch("2026-12-22", 21, 1),
                dayISO = dayIso,
                zoneID = zone.id,
                union13 = true,
                importedKeys = emptyList(),
                storedKeys = emptyList(),
                nativeKeys = sampleNativeKeys,
                numericAnswers = emptyList(),
                doseIds = afterMagDoseRemoved.map { it.id },
            ),
            answersByNormalizedKey = storedAnswers,
        )
        assertEquals(15, restoredProj.total)
        assertEquals(4, restoredProj.answered)
        assertTrue("Did you take magnesium?" in restoredProj.orderedIds)
    }

    @Test
    fun behavioursAdapterEnforcesEntriesEnvelopeCustomCreationStructuredTrialsAndSplitGenerationRevision() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        var biohackRev = 17L
        val storedTrials = mutableListOf<String>()
        val storedCustomBehaviours = mutableListOf<String>()
        var storedMetabolicJson: String? = null
        var journalDayPayload = """{"day":"2026-12-22","from":"2026-12-22","to":"2026-12-22","entries":[{"day":"2026-12-22","question":"Did you eat breakfast?","answeredYes":true},{"day":"2026-12-22","question":"Did you take creatine?","answeredYes":true,"numericValue":5.0}]}"""

        BehavioursAdapter.resetForTest()
        try {
            var activeGen = 3L
            BehavioursAdapter.hostGenerationProvider = { activeGen }
            BehavioursAdapter.hostJournalPathProvider = { "/tmp/synthetic-biohack.sqlite" }
            BehavioursAdapter.runtimeAvailableOverride = { true }
            BehavioursAdapter.runtimeCallOverride = { op, raw ->
                val args = JSONObject(raw)
                calls += op to args
                when (op) {
                    "journal.day" -> journalDayPayload
                    "journal.insertIfAbsent" -> {
                        val q = args.getString("question")
                        JSONObject().put("inserted", q != "Did you take creatine?").toString()
                    }
                    "input.journalWrite" -> """{"ok":true,"kept":[]}"""
                    "input.journalDelete" -> """{"ok":true,"undoId":"u1"}"""
                    "biohack.behaviourRead" -> JSONObject()
                        .put("journalRevision", biohackRev)
                        .put("payloadsJson", org.json.JSONArray(storedCustomBehaviours))
                        .toString()
                    "biohack.replaceCustomBehaviours" -> {
                        storedCustomBehaviours.clear()
                        val arr = args.getJSONArray("items")
                        for (i in 0 until arr.length()) storedCustomBehaviours += arr.getJSONObject(i).toString()
                        biohackRev++
                        JSONObject().put("count", storedCustomBehaviours.size).toString()
                    }
                    "biohack.doseRead.window" -> JSONObject()
                        .put("journalRevision", biohackRev)
                        .put("payloadsJson", org.json.JSONArray())
                        .toString()
                    "biohack.trialRead" -> when (args.getString("op")) {
                        "listTrials" -> JSONObject().put("journalRevision", biohackRev).put("payloadsJson", org.json.JSONArray(storedTrials)).toString()
                        "listEvidence" -> JSONObject().put("journalRevision", biohackRev).put("payloadsJson", org.json.JSONArray()).toString()
                        else -> """{"error":"invalid"}"""
                    }
                    "biohack.metabolicRead" -> {
                        assertEquals("metabolicLog", args.getString("op"))
                        assertEquals("2026-12-22", args.getString("date"))
                        JSONObject()
                            .put("journalRevision", biohackRev)
                            .put("payloadJson", storedMetabolicJson ?: JSONObject.NULL)
                            .toString()
                    }
                    "biohack.metabolicWrite" -> {
                        val decodedLog = BiohackJsonCodec.decodeMetabolic(args.getString("payloadJson"))
                        assertEquals("2026-12-22", decodedLog.date)
                        storedMetabolicJson = args.getString("payloadJson")
                        biohackRev++
                        JSONObject().put("ok", true).put("changed", true).put("journalRevision", biohackRev).toString()
                    }
                    "biohack.trialWrite" -> {
                        assertEquals(if (storedTrials.isEmpty()) "activateTrial" else "updateTrial", args.getString("op"))
                        assertEquals(biohackRev, args.getLong("expectedRevision"))
                        val decoded = BiohackJsonCodec.decodeTrial(args.getString("payloadJson"))
                        storedTrials.removeAll { BiohackJsonCodec.decodeTrial(it).protocol.trialId == decoded.protocol.trialId }
                        storedTrials += args.getString("payloadJson")
                        biohackRev++
                        JSONObject().put("ok", true).put("changed", true).put("journalRevision", biohackRev).toString()
                    }
                    "biohack.journalRevision" -> JSONObject().put("journalRevision", biohackRev).toString()
                    "read.day" -> """{"day":"2026-12-23","hrv":64.0}"""
                    else -> """{"error":"unexpected_$op"}"""
                }
            }

            // Blocker #28: decodes `entries` envelope and rejects unaligned `numericAnswers` (never maps meal protein onto breakfast).
            val badProteinReq = BehavioursRequest(3L, "live", 0L, 1_798_000_000L, "2026-12-22", "Australia/Perth", true, emptyList(), emptyList(), emptyList(), listOf(142.0), emptyList())
            assertEquals(CoreStoreError.Invalid, (BehavioursAdapter.behaviours(badProteinReq) as Result.Err).error)

            val okRead = (BehavioursAdapter.behaviours(badProteinReq.copy(numericAnswers = emptyList())) as Result.Ok).value
            assertEquals(3L, okRead.generation)
            val breakfastIdx = okRead.orderedIds.indexOf("Did you eat breakfast?")
            assertEquals(1.0, okRead.answers[breakfastIdx]!!, 1e-6)
            assertEquals(5.0, okRead.answers[okRead.orderedIds.indexOf("Did you take creatine?")]!!, 0.0)
            assertTrue("numeric:Did you take creatine?" in okRead.missingReasons)

            val readRequest = badProteinReq.copy(numericAnswers = emptyList())
            val envelope = JSONObject(journalDayPayload)
            for (field in listOf("day", "from", "to", "entries")) {
                journalDayPayload = JSONObject(envelope.toString()).apply { remove(field) }.toString()
                assertEquals(field, CoreStoreError.Decode, BehavioursAdapter.behaviours(readRequest).errorOrNull())
            }
            for (invalid in listOf(
                "[]",
                """{"day":"2026-12-22","from":"2026-12-22","to":"2026-12-22","rows":[]}""",
                envelope.toString().replace("2026-12-22", "2026-12-21"),
                JSONObject(envelope.toString()).apply { getJSONArray("entries").getJSONObject(1).put("numericValue", "5") }.toString(),
                JSONObject(envelope.toString()).apply { getJSONArray("entries").getJSONObject(0).remove("answeredYes") }.toString(),
            )) {
                journalDayPayload = invalid
                assertEquals(invalid, CoreStoreError.Decode, BehavioursAdapter.behaviours(readRequest).errorOrNull())
            }
            journalDayPayload = envelope.toString()
            val keyed = BehavioursAdapter.behaviours(
                readRequest.copy(
                    nativeKeys = listOf("Did you take creatine?", "Question B", "Question A"),
                    numericAnswers = listOf(99.0, 0.0, 1.0),
                    importedKeys = listOf("Question A", "Did you take creatine?"),
                ),
            ).getOrNull()!!
            assertEquals(5.0, keyed.answers[keyed.orderedIds.indexOf("Did you take creatine?")]!!, 0.0)
            assertEquals(0.0, keyed.answers[keyed.orderedIds.indexOf("Question B")]!!, 0.0)
            assertEquals(1.0, keyed.answers[keyed.orderedIds.indexOf("Question A")]!!, 0.0)
            assertEquals(CoreStoreError.Stale, BehavioursAdapter.behaviours(readRequest.copy(generation = 0L)).errorOrNull())
            activeGen = 0L
            assertEquals(CoreStoreError.Stale, BehavioursAdapter.behaviours(readRequest).errorOrNull())
            activeGen = 3L

            // Blocker #31 & #32: custom behaviour creation writes `biohack.replaceCustomBehaviours`, never `input.journalWrite` Yes;
            // stale generation vs stale expectedRevision are validated independently.
            val staleGenCustom = CheckInChange("live", 2L, "2026-12-22", "Australia/Perth", "op1", okRead.sourceRevision, "custom:numeric:g", listOf("Did you take creatine?"))
            assertEquals(CoreStoreError.Stale, (BehavioursAdapter.applyCheckIn(staleGenCustom) as Result.Err).error)

            val writeCountBeforeCustom = calls.count { it.first == "input.journalWrite" }
            val customReceipt = (BehavioursAdapter.applyCheckIn(staleGenCustom.copy(generation = 3L)) as Result.Ok).value
            assertEquals(listOf("Did you take creatine?"), customReceipt.committed)
            assertEquals(writeCountBeforeCustom, calls.count { it.first == "input.journalWrite" })
            assertEquals(1, storedCustomBehaviours.size)
            assertTrue(customReceipt.revision > okRead.sourceRevision)
            assertEquals("COUNT", JSONObject(storedCustomBehaviours.single()).getString("answerKind"))
            assertEquals(
                CoreStoreError.Stale,
                BehavioursAdapter.applyCheckIn(staleGenCustom.copy(generation = 3L, expectedRevision = 0L)).errorOrNull(),
            )
            assertEquals(1, storedCustomBehaviours.size)

            // Stale expectedRevision with current generation=3L is rejected independently of hostGenerationProvider.
            val staleRevCheckIn = CheckInChange("live", 3L, "2026-12-22", "Australia/Perth", "op_stale_rev", customReceipt.revision + 99L, "bool:true", listOf("Did you eat breakfast?"))
            assertEquals(CoreStoreError.Stale, (BehavioursAdapter.applyCheckIn(staleRevCheckIn) as Result.Err).error)

            // Recurring defaults (`apply_defaults`) conditionally inserts absent questions and records existing ones in `unapplied`.
            val defaultsReceipt = (BehavioursAdapter.applyCheckIn(
                CheckInChange("live", 3L, "2026-12-22", "Australia/Perth", "op_defaults", customReceipt.revision, "apply_defaults", listOf("Did you eat breakfast?", "Did you drink any alcohol?=false", "Did you take creatine?")),
            ) as Result.Ok).value
            assertEquals(listOf("Did you eat breakfast?", "Did you drink any alcohol?"), defaultsReceipt.committed)
            assertEquals(listOf("Did you take creatine?"), defaultsReceipt.unapplied)

            // Boolean clear protects numeric reading; numeric clear deletes it; unknown draft fails closed.
            val boolClear = CheckInChange("live", 3L, "2026-12-22", "Australia/Perth", "op2", defaultsReceipt.revision, "clear:bool", listOf("Did you take creatine?"))
            val boolClearReceipt = (BehavioursAdapter.applyCheckIn(boolClear) as Result.Ok).value
            assertEquals(listOf("Did you take creatine?"), boolClearReceipt.unapplied)

            val numClear = CheckInChange("live", 3L, "2026-12-22", "Australia/Perth", "op3", boolClearReceipt.revision, "clear:numeric", listOf("Did you take creatine?"))
            val refusedClear = BehavioursAdapter.applyCheckIn(
                numClear.copy(canonicalIds = listOf("Did you eat breakfast?")),
            ).getOrNull()!!
            assertEquals(listOf("Did you eat breakfast?"), refusedClear.unapplied)
            assertTrue(calls.none { it.first == "input.journalDelete" })
            val numClearReceipt = (BehavioursAdapter.applyCheckIn(numClear) as Result.Ok).value
            assertEquals(listOf("Did you take creatine?"), numClearReceipt.committed)

            val badDraft = CheckInChange("live", 3L, "2026-12-22", "Australia/Perth", "op4", numClearReceipt.revision, "unrecognized_draft", listOf("Did you eat breakfast?"))
            assertEquals(CoreStoreError.Invalid, (BehavioursAdapter.applyCheckIn(badDraft) as Result.Err).error)

            // Blocker #29 & #32: `trials` sends `op=metabolicLog` + `date`, returns `journalRevision`, rejects raw invalid drafts,
            // and encodes valid `BiohackJsonCodec` TrialRecord & MetabolicDayLog JSON.
            val initialTrials = (BehavioursAdapter.trials(TrialsRequest(3L, "live", 0L, 1_798_000_000L, "2026-12-22", "Australia/Perth", null, null)) as Result.Ok).value
            assertEquals(biohackRev, initialTrials.sourceRevision)

            val invalidTrialCmd = TrialCommand("live", 3L, "2026-12-22", "Australia/Perth", "top1", initialTrials.sourceRevision, null, "new", "bogus_raw_token")
            assertEquals(CoreStoreError.Invalid, (BehavioursAdapter.applyTrial(invalidTrialCmd) as Result.Err).error)
            assertTrue(storedTrials.isEmpty())

            val freezeCmd = TrialCommand(
                sessionId = "live",
                generation = 3L,
                dayISO = "2026-12-22",
                zoneID = "Australia/Perth",
                operationId = "top2",
                expectedRevision = initialTrials.sourceRevision,
                trialId = null,
                protocolId = "new",
                draftId = "freeze:Magnesium Glycinate|dose=400.0|active=14|washout=7|metric=HRV_MS",
            )
            val trialReceipt = (BehavioursAdapter.applyTrial(freezeCmd) as Result.Ok).value
            assertEquals("T-101", trialReceipt.trialId)
            assertEquals(biohackRev, trialReceipt.revision)
            val decodedTrial = BiohackJsonCodec.decodeTrial(storedTrials.single())
            assertEquals("Magnesium Glycinate", decodedTrial.protocol.compound)
            assertEquals(400.0, decodedTrial.protocol.doseMg, 1e-6)
            assertEquals(14, decodedTrial.protocol.activeDaysRequired)
            assertEquals(7, decodedTrial.protocol.washoutDays)

            val confCmd = TrialCommand("live", 3L, "2026-12-22", "Australia/Perth", "top3", trialReceipt.revision, "T-101", "T-101", "toggle_confounder:ALCOHOL")
            val confReceipt = (BehavioursAdapter.applyTrial(confCmd) as Result.Ok).value
            assertEquals(biohackRev, confReceipt.revision)
            val refreshedTrials = (BehavioursAdapter.trials(TrialsRequest(3L, "live", 0L, 1_798_000_000L, "2026-12-22", "Australia/Perth", null, null)) as Result.Ok).value
            assertEquals(listOf("ALCOHOL"), refreshedTrials.confounders)

            val current = confCmd.copy(expectedRevision = refreshedTrials.sourceRevision)
            val writeCount = calls.count { it.first.endsWith("Write") }
            for (bad in listOf(
                "advance:garbage", "end:", "observe:NaN", "observe:1:", "observe:1:2026-12-22:extra",
                "record_observation:2026-12-22:12:extra", "toggle_confounder:UNKNOWN",
                "freeze:Only a name", "create:A|dose=invalid", "create:A|metric=not_HRV",
                "create:A|dose=10|dose=100", "create:A|bad", "supersede:A", storedTrials.single(),
            )) {
                assertEquals(bad, CoreStoreError.Invalid, BehavioursAdapter.applyTrial(current.copy(draftId = bad)).errorOrNull())
            }
            for (stale in listOf(
                current.copy(expectedRevision = 0L), current.copy(generation = 0L),
                current.copy(draftId = freezeCmd.draftId), current.copy(draftId = freezeCmd.draftId + "|supersede=T-999"),
            )) {
                assertEquals(CoreStoreError.Stale, BehavioursAdapter.applyTrial(stale).errorOrNull())
            }
            assertEquals(writeCount, calls.count { it.first.endsWith("Write") })
            assertEquals(refreshedTrials.sourceRevision, biohackRev)
            val observed = BehavioursAdapter.applyTrial(current.copy(draftId = "record_observation:2026-12-22")).getOrNull()!!
            assertEquals(biohackRev, observed.revision)
            val updated = BiohackJsonCodec.decodeTrial(storedTrials.single())
            assertEquals(decodedTrial.protocol, updated.protocol)
            assertEquals("2026-12-22", updated.baselineObservations.single().date)
            assertEquals(64.0, updated.baselineObservations.single().metricValue, 0.0)
            assertEquals("ALCOHOL", updated.baselineObservations.single().confounders.single().name)
        } finally {
            BehavioursAdapter.resetForTest()
        }
    }
}
