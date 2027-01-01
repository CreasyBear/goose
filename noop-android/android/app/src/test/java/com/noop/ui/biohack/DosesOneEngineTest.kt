package com.noop.ui.biohack

import android.os.Looper
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkSnapshotLoader
import com.noop.domain.GooseSessionClocks
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreWearerBody
import com.noop.core.CoreGooseWire
import com.noop.core.Float32Samples
import com.noop.data.JournalStore
import com.noop.prefs.ProfileStore
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import com.noop.ui.presenter.DosesCurveSeries
import com.noop.ui.presenter.JournalPresenter
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * The Doses day on one engine: what it asks the core for, and what it draws from the answer.
 *
 * The seam stands in for JNI and records the arguments, so these assert the day's own decisions — the body it sends,
 * the bedtime it sends — rather than the core's arithmetic, which `CoreBiohackBodyArgsTests` pins on the Swift side.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class DosesOneEngineTest {
    private lateinit var app: NoopApplication
    private val zone: ZoneId = ZoneId.systemDefault()

    /** Every `biohack.snapshot24h` call the seam saw, in order. */
    private val snapshotCalls = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()

    /**
     * The Doses day's own call: the one that carries the day's bedtime. The page also makes a programs-only call
     * (`JournalCoreReads`, when the answer has no programs) with no body and no bedtime, after the day's, so the last
     * call is not the day's (gate 2's triage). Null when the day made no such call, which fails every test here.
     */
    private val snapshotArgs: JSONObject? get() = snapshotCalls.firstOrNull { it.has("bedtimeEpochSec") }

    /** What the seam answers `biohack.snapshot24h` with; a test sets its own river and on-board rows. */
    @Volatile private var snapshotAnswer: String? = null

    /** A valid, empty `biohack.snapshot24h` answer: the day gets an answer, and draws nothing from it. */
    private val emptyAnswer: String get() = JSONObject()
        .put("riverStartEpochSec", 0L)
        .put("riverEndEpochSec", 86_400L)
        .put("sampleCount", 0)
        .put("nowEpochSec", 0L)
        .put("onBoardMassTotalMg", 0.0)
        .put("rivers", JSONArray())
        .put("onBoard", JSONArray())
        .put("forecasts", JSONArray())
        .put("overlaps", JSONArray())
        .put("dueCheckIns", JSONArray())
        .toString()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as NoopApplication
        snapshotCalls.clear()
        snapshotAnswer = emptyAnswer
        com.noop.biohack.FakeCoreBiohackSeam.install()
        // The core answers with what the Profile page sent it.
        CoreWearerBody.callSeam = { op, _ -> if (op == "read.body") CoreWearerBody.args(ProfileStore.from(app).entered()).toString() else null }
        CoreBiohack.callSeam = { op, args ->
            if (op == CoreBiohack.SNAPSHOT_24H) {
                snapshotCalls += JSONObject(args)
                snapshotAnswer
            } else if (op.startsWith("biohack.")) {
                com.noop.biohack.FakeCoreBiohackSeam.dispatch(op, args)
            } else {
                null
            }
        }
    }

    @After
    fun tearDown() {
        com.noop.biohack.FakeCoreBiohackSeam.uninstall()
        CoreWearerBody.callSeam = null
        CoreGoose.callSeam = null
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(app)
            if (admission?.isSampleMode == true) admission.exitSampleMode()
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    private fun argsOfTheDay(): JSONObject {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        runBlocking { JournalStore.loadDosesDay(app, day, zone) }
        return requireNotNull(snapshotArgs) { "the Doses day did not call biohack.snapshot24h" }
    }

    /**
     * The day used to build its own body, with `sex = profile?.sex ?: "male"` and no weigh-in at all. It now sends the
     * one resolved body every `biohack.*` call sends, which for a 92 kg man means the river is his: two drinks peak at
     * 0.029 g/dL instead of the standard body's 0.041.
     */
    @Test
    fun theDosesDayAsksTheCoreForTheWearersOwnBody() {
        ProfileStore.from(app).apply {
            weightKg = 92.0
            manualWeightOverride = true
            sex = "male"
        }
        val args = argsOfTheDay()
        assertEquals(92.0, args.getDouble("bodyWeightKg"), 0.0)
        assertEquals("male", args.getString("bodySex"))
    }

    /** Nobody writes a row that the user did not make: an empty journal that is opened and read stays empty. */
    @Test
    fun openingAnEmptyJournalWritesNoRow() {
        argsOfTheDay()
        val store = BiohackStoreProvider.openOrShut(app)
        assertEquals(emptyList<Any>(), store.listStack() + store.listAllDoses() + store.activeSchedules() + store.listPresets() + store.listInventory())
    }

    /** The deleted rule's own bug: a wearer who never chose a sex was modelled as a man, worth about 10% of the BAC. */
    @Test
    fun aWearerWhoNeverChoseASexIsUnspecifiedAndNeverMale() {
        ProfileStore.from(app).apply {
            weightKg = 81.0
            manualWeightOverride = true
        }
        val args = argsOfTheDay()
        assertEquals(81.0, args.getDouble("bodyWeightKg"), 0.0)
        assertEquals("unspecified", args.getString("bodySex"))
    }

    /**
     * One bedtime for the day: the bedtime logged for it reaches the op and the page's own field, where the op used to
     * get the logged-or-planned hour and `goose.substancesCore` got the onset of the night just measured.
     */
    @Test
    fun theOpAndThePageShareTheDaysOneBedtime() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val logged = day.atTime(22, 30).atZone(zone).toEpochSecond()
        BiohackStoreProvider.openOrShut(app).saveMetabolicLog(MetabolicDayLog(date = day.toString(), bedtimeEpochSec = logged))

        val data = runBlocking { JournalStore.loadDosesDay(app, day, zone) }
        val args = requireNotNull(snapshotArgs) { "the Doses day did not call biohack.snapshot24h" }
        assertEquals(logged, args.getLong("bedtimeEpochSec"))
        assertEquals(logged, data.snapshot24h.plannedBedtimeEpochSec)
    }

    /** DOSES-056: a day that is over asks for its levels at its own bedtime, today's asks for now. */
    @Test
    fun aPastDaysLevelsAreAskedForAtThatDaysBedtime() {
        val past = GooseSessionClocks.current().capture(zone).logicalDay.minusDays(2)
        val data = runBlocking { JournalStore.loadDosesDay(app, past, zone) }
        val bed = JournalStore.plannedBedtimeFor(past, zone)
        assertEquals(bed, requireNotNull(snapshotArgs).getLong("nowEpochSec"))
        assertEquals(bed, data.levelAtEpochSec)

        snapshotCalls.clear()
        val before = java.time.Instant.now().epochSecond
        assertTrue(argsOfTheDay().getLong("nowEpochSec") >= before)
    }

    private fun daily(id: String, compound: String, mg: Double, start: Long) = com.noop.biohack.pk.DoseSchedule(
        id = id, compoundId = compound, startEpochSec = start,
        steps = listOf(com.noop.biohack.pk.TitrationStep(0, com.noop.biohack.pk.DoseQuantity(mg, com.noop.biohack.pk.DoseUnit.MG), 24.0, 60)),
    )

    /**
     * DOSES-069, DOSES-110, SUPPLY-049: a stack is one `biohack.takeDue`. It carries the vial of the row that names one, and
     * the vial picked for the row with two, which cannot be taken before. The core stores its own amounts, and one Undo takes
     * every dose back.
     */
    @Test
    fun aDueStackIsTakenInOneCallWithTheVialItsRowShows() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val at = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val store = BiohackStoreProvider.openOrShut(app)
        val start = day.minusDays(3).atTime(8, 0).atZone(zone).toEpochSecond()
        store.upsertSchedule(daily("sema", "semaglutide_sc", 0.25, start))
        store.upsertSchedule(daily("tirz", "tirzepatide_sc", 2.5, start))
        val a = com.noop.data.CannedDue.vial("lot_a", "Vial A")
        val b = com.noop.data.CannedDue.vial("lot_b", "Vial B")
        com.noop.biohack.FakeCoreBiohackSeam.usableVials = mapOf("sema" to listOf(a), "tirz" to listOf(a, b))

        val due = com.noop.data.DueReads.load(app, com.noop.biohack.pk.ClinicalCatalog.ALL, at, zone)
        val waiting = due.items.single { it.needsVial }
        assertEquals("tirz", waiting.scheduleId)
        assertTrue("a dose that waits for its vial is not taken", runCatching { JournalStore.takeDueLive(app, due.items, at * 1_000L, zone) }.isFailure)
        assertTrue(store.listAllDoses().isEmpty())
        // A row read before the step changed still names the old amount. What is stored is the schedule's.
        val picked = due.items.map { if (it.needsVial) it.drawnFrom(it.usableVials.single { v -> v.lot.lotId == "lot_b" }) else it }
        val rows = picked.map { it.copy(doseQuantity = com.noop.biohack.pk.DoseQuantity(9.0, com.noop.biohack.pk.DoseUnit.MG)) }
        val take = JournalStore.takeDueLive(app, rows, at * 1_000L, zone)
        assertEquals(2, take.doses.size)
        val lots = requireNotNull(com.noop.biohack.FakeCoreBiohackSeam.lastTakeDue).getJSONObject("lotDecisions")
        assertEquals(setOf("sema", "tirz"), lots.keys().asSequence().toSet())
        assertEquals("acceptedSuggestion", lots.getJSONObject("sema").getJSONObject("confirmed").getString("source"))
        val stored = store.listAllDoses().associateBy { it.scheduleId }
        assertNotNull(take.takeId)
        assertEquals(rows.map { it.slotKey }, take.doses.map { it.slotKey })
        assertEquals(stored.mapValues { it.value.id }, take.doses.associate { it.scheduleId to it.doseId })
        assertEquals(0.25, stored.getValue("sema").doseAmount, 0.0)
        assertEquals("lot_a", stored.getValue("sema").lotId)
        assertEquals("lot_b", stored.getValue("tirz").lotId)

        assertTrue("a second tap stores nothing", JournalStore.takeDueLive(app, rows, at * 1_000L, zone).isEmpty)
        // A dose that was changed since keeps the whole Take, and the reason is in words.
        val asTaken = stored.getValue("sema")
        store.updateDose(asTaken.copy(doseAmount = 0.5))
        val refused = runCatching { JournalStore.undoTakeLive(app, take, at * 1_000L + 30_000L) }.exceptionOrNull()
        assertTrue("$refused", refused is com.noop.biohack.SaidRefusal && refused.message.orEmpty().startsWith("Not undone."))
        assertEquals(setOf(0.5, stored.getValue("tirz").doseAmount), store.listAllDoses().map { it.doseAmount }.toSet())
        store.updateDose(asTaken)

        assertTrue(JournalStore.undoTakeLive(app, take, at * 1_000L + 60_000L))
        assertTrue(store.listAllDoses().isEmpty())
        assertFalse("one Undo, once", JournalStore.undoTakeLive(app, take, at * 1_000L + 90_000L))

        val none = JournalStore.takeDueLive(app, listOf(waiting.drawnFrom(null)), at * 1_000L + 120_000L, zone)
        assertEquals("no vial is an answer too", 1, none.doses.size)
        assertEquals(null, store.listAllDoses().single().lotId)
    }

    @Test
    fun journalOnlyConfirmsTheItemsInOneValidTakeReplyEvenWithOccupiedSlots() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val at = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val nowMs = at * 1_000L + 173L
        val store = BiohackStoreProvider.openOrShut(app)
        store.upsertSchedule(daily("first", "caffeine", 100.0, at - 3_600))
        store.upsertSchedule(daily("second", "l_theanine", 200.0, at - 3_600))
        val rows = com.noop.data.DueReads.load(app, com.noop.biohack.pk.ClinicalCatalog.ALL, at, zone).items
        assertEquals(2, rows.size)
        val core = checkNotNull(CoreBiohack.callSeam)
        var reply: String? = null
        var calls = 0
        var slotReads = 0
        CoreBiohack.callSeam = { op, args ->
            if (op == "biohack.doseRead" && JSONObject(args).optString("op") == "findDoseByExternalRef") slotReads++
            if (op == CoreBiohack.TAKE_DUE) {
                calls++
                reply ?: core(op, args).also { reply = it }
            } else core(op, args)
        }
        suspend fun take() = JournalStore.takeDueLive(app, rows, nowMs, zone)
        val saved = take()
        assertEquals(1, calls)
        val original = checkNotNull(reply)
        val group = JSONObject(original).getJSONObject("receipt")
        assertEquals(group.getString("stackCaptureId"), saved.takeId)
        assertEquals(nowMs, group.getLong("committedAtMs"))
        assertFalse(group.has("insertedDoseIds"))
        assertEquals(2, group.getJSONArray("itemReceipts").length())
        assertEquals(store.listAllDoses().map { it.id }.toSet(), saved.doses.map { it.doseId }.toSet())

        for (status in listOf("ALREADY_LOGGED", "NOT_TAKEABLE")) {
            reply = JSONObject().put("status", status).toString()
            val before = calls
            val empty = take()
            assertTrue(empty.isEmpty)
            assertNull(empty.takeId)
            assertEquals(before + 1, calls)
        }
        suspend fun refused(change: (JSONObject, JSONObject, JSONArray, JSONObject) -> Unit) {
            val root = JSONObject(original)
            val receipt = root.getJSONObject("receipt")
            val items = receipt.getJSONArray("itemReceipts")
            change(root, receipt, items, items.getJSONObject(0))
            reply = root.toString()
            val before = calls
            val error = runCatching { take() }.exceptionOrNull()
            assertTrue("invalid Take receipt should fail closed", error is com.noop.core.CoreBiohackException)
            assertEquals("decoding must never repeat the mutation", before + 1, calls)
        }
        refused { root, _, _, _ -> root.put("status", "ALREADY_LOGGED") }
        refused { root, _, _, _ -> root.put("status", "UNKNOWN") }
        refused { root, _, _, _ -> root.remove("receipt") }
        refused { _, receipt, _, _ -> receipt.put("stackCaptureId", " ") }
        refused { _, receipt, _, _ -> receipt.put("groupId", "foreign") }
        refused { _, receipt, _, _ -> receipt.put("dayIso", day.minusDays(1).toString()) }
        refused { _, receipt, _, _ -> receipt.put("committedAtMs", nowMs - 1) }
        refused { _, receipt, _, _ -> receipt.put("itemReceipts", JSONArray()) }
        refused { _, receipt, _, _ -> receipt.put("itemReceipts", "missing") }
        refused { _, receipt, _, _ ->
            receipt.remove("itemReceipts")
            receipt.put("insertedDoseIds", JSONArray(saved.doses.map { it.doseId }))
        }
        refused { _, _, items, first -> items.put(1, JSONObject(first.toString()).put("doseId", "other")) }
        refused { _, _, items, first -> first.put("doseId", items.getJSONObject(1).getString("doseId")) }
        refused { _, _, _, first -> first.put("doseId", "") }
        refused { _, _, _, first -> first.put("doseId", first.getString("slotKey")) }
        refused { _, receipt, _, first -> first.put("doseId", receipt.getString("stackCaptureId")) }
        refused { _, _, _, first -> first.put("slotKey", "other") }
        refused { _, _, _, first -> first.put("scheduleId", "other") }
        refused { _, _, _, first -> first.put("compoundId", "other") }
        refused { _, _, _, first -> first.put("widgetRequestId", "android-take:other") }
        refused { _, _, _, first -> first.put("committedAtMs", nowMs + 1) }
        assertEquals(0, slotReads)
        assertEquals(2, store.listAllDoses().size)
        assertTrue(JournalStore.undoTakeLive(app, saved, nowMs + 1))
        assertTrue(store.listAllDoses().isEmpty())
    }

    /** DOSES-069: the core refuses the vial a due row named, and the row says which vial and why instead of the core's sentence. */
    @Test
    fun aRefusedTakeSaysWhichVialAndWhy() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val at = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val store = BiohackStoreProvider.openOrShut(app)
        store.upsertSchedule(daily("sema", "semaglutide_sc", 0.25, day.minusDays(3).atTime(8, 0).atZone(zone).toEpochSecond()))
        val item = com.noop.data.DueReads.load(app, com.noop.biohack.pk.ClinicalCatalog.ALL, at, zone).items.single()
        CoreBiohack.callSeam = { op, args ->
            if (op != CoreBiohack.TAKE_DUE) com.noop.biohack.FakeCoreBiohackSeam.dispatch(op, args)
            else """{"error":"semaglutide_sc: lotTooSmall. Not enough is left in Vial A.","refusal":{"reason":"lotTooSmall","compoundId":"semaglutide_sc","compoundName":"semaglutide_sc","lotId":"lot_a","lotLabel":"Vial A","doseIndex":0}}"""
        }
        val state = com.noop.ui.today.TodayDoseWriteState()
        val refused = com.noop.ui.today.TodayDoseWriteController.confirmScheduleStack(state, listOf(item), null, store, at, kotlinx.coroutines.Dispatchers.Unconfined)
        assertFalse(refused.committed)
        assertEquals("Not saved. Vial A does not have enough left for Semaglutide.", refused.state.lastError)
        assertTrue(store.listAllDoses().isEmpty())
    }

    /** TODAY-040: the core reads any mark on a slot as a skip, so undoing one removes the mark and the dose is offered again. */
    @Test
    fun undoingASkipBringsTheDoseBack() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val at = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val store = BiohackStoreProvider.openOrShut(app)
        store.upsertSchedule(daily("sema", "semaglutide_sc", 0.25, day.minusDays(3).atTime(8, 0).atZone(zone).toEpochSecond()))
        suspend fun due() = com.noop.data.DueReads.load(app, com.noop.biohack.pk.ClinicalCatalog.ALL, at, zone).items
        val item = due().single()
        val skipped = com.noop.ui.today.TodayDoseWriteController.skipScheduleItem(com.noop.ui.today.TodayDoseWriteState(), item, store, kotlinx.coroutines.Dispatchers.Unconfined)
        assertTrue(skipped.committed)
        assertTrue(due().isEmpty())
        val undone = com.noop.ui.today.TodayDoseWriteController.undoReceipt(skipped.state, emptyList(), item, store, kotlinx.coroutines.Dispatchers.Unconfined)
        assertTrue(undone.committed)
        assertTrue("no mark is left for the core to read", store.listFoodSuppressions().isEmpty())
        assertEquals(item.slotKey, due().single().slotKey)
    }

    /**
     * PROGRAMS-009: the dashed tail is the core's plan, told that the titration waits for its doses. With no answer there is
     * no tail, rather than one that steps up by date.
     */
    @Test
    fun theForecastIsTheCoresAndCarriesHowAStepEnds() = runBlocking {
        val spec = com.noop.biohack.pk.ClinicalCatalog.SEMAGLUTIDE_SC
        val asOf = 1_796_083_200L
        val titration = daily("sema", spec.id, 0.25, asOf - 86_400L).let { s ->
            s.copy(
                steps = s.steps + com.noop.biohack.pk.TitrationStep(1, com.noop.biohack.pk.DoseQuantity(0.5, com.noop.biohack.pk.DoseUnit.MG), 24.0, 28),
                stepAdvanceMode = com.noop.biohack.pk.StepAdvanceMode.ACTUAL_DOSE_ALIGNED,
            )
        }
        var sent: JSONObject? = null
        val samples = com.noop.core.Float32Base64.encode(floatArrayOf(1f, 0.5f))
        CoreGoose.callSeam = { op, args ->
            sent = JSONObject(args)
            assertEquals(CoreGoose.SUBSTANCES_CORE, op)
            JSONObject(emptyAnswer).put(
                "forecasts",
                JSONArray().put(
                    JSONObject().put("scheduleId", "sema").put("compoundId", spec.id).put("startEpochSec", asOf).put("stepSec", 3_600L)
                        .put("plannedDoseEpochsSec", JSONArray(listOf(asOf + 3_600L))).put("centralSamples", samples),
                ),
            ).toString()
        }
        val tail = requireNotNull(JournalStore.adherentForecast(spec, titration, asOf, zone, emptyList()))
        assertEquals(listOf(asOf + 3_600L), tail.plannedDoseEpochsSec)
        assertEquals(listOf(1.0, 0.5), tail.points.map { it.centralCanonical })
        assertEquals("ACTUAL_DOSE_ALIGNED", requireNotNull(sent).getJSONArray("schedules").getJSONObject(0).getString("stepAdvanceMode"))
        CoreGoose.callSeam = { _, _ -> emptyAnswer }
        assertEquals(null, JournalStore.adherentForecast(spec, titration, asOf, zone, emptyList()))
    }

    /** RECOVERY-009: the page's night is the one woken from that day, however long the next one is. */
    @Test
    fun recoveryReadsTheNightThatEndedOnItsDayNotTheLongerOneAfterIt() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay.minusDays(3)
        fun night(startDay: java.time.LocalDate, hours: Long): com.noop.core.CoreRead.Night {
            val start = startDay.atTime(22, 0).atZone(zone).toEpochSecond()
            return com.noop.core.CoreRead.Night(start, start + hours * 3_600L, null, null, null, false, emptyList())
        }
        val own = night(day.minusDays(1), 6)
        val next = night(day, 9)
        val pk = requireNotNull(
            JournalStore.loadRecoveryPreSleepPk(app, day, zone) { from, to -> listOf(own, next).filter { it.endTs > from && it.startTs < to } },
        )
        assertEquals(own.startTs, pk.nightStartEpochSec)
        assertEquals(own.endTs, pk.nightEndEpochSec)
    }

    /** RECOVERY-024: with no recorded night the evening's doses are still read, and nothing calls it a night. */
    @Test
    fun recoverySaysThereWasNoNightAndStillReadsTheDoses() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val evening = day.minusDays(1).atTime(20, 0).atZone(zone).toEpochSecond()
        BiohackStoreProvider.openOrShut(app).logDose(DoseEvent("late-coffee", "caffeine", "Caffeine", 100.0, evening, 5.5))
        val pk = requireNotNull(JournalStore.loadRecoveryPreSleepPk(app, day, zone) { _, _ -> emptyList() })
        assertFalse(pk.nightRecorded)
        assertEquals(listOf("late-coffee"), pk.bedtimeLoad.map { it.primaryDoseId })
    }

    @Test
    fun withNoLoggedOrPlannedBedtimeTheOpGetsNone() {
        assertFalse("the core assumes one and says so", argsOfTheDay().has("bedtimeEpochSec"))
    }

    /** The answer the seam gives, from the wire type itself rather than hand-written JSON. */
    private fun coreAnswer(
        rivers: List<CoreGooseWire.CoreSubstancesSnapshot.River> = emptyList(),
        onBoard: List<CoreGooseWire.CoreSubstancesSnapshot.OnBoard> = emptyList(),
        riverStartEpochSec: Long,
        riverEndEpochSec: Long,
    ): String = CoreGooseWire.encode(
        CoreGooseWire.CoreSubstancesSnapshot(
            riverStartEpochSec = riverStartEpochSec,
            riverEndEpochSec = riverEndEpochSec,
            nowEpochSec = riverStartEpochSec,
            rivers = rivers,
            onBoard = onBoard,
            onBoardMassTotalMg = onBoard.sumOf { it.activeNowCanonical },
            forecasts = emptyList(),
            overlaps = emptyList(),
            dueCheckIns = emptyList(),
        ),
    ).put("sampleCount", rivers.firstOrNull()?.centralSamples?.values?.size ?: 0).toString()

    private fun tracksFor(day: LocalDate) =
        runBlocking { JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H) }.tracks

    /**
     * A compound whose peak is under the core's river floor still has an on-board row: the deck keeps its amount and
     * the chart draws no lane, which is what the data says. The deck's unit, half-life and hour fraction are the
     * core's own keys, not a catalogue lookup and not a resample.
     */
    @Test
    fun aCompoundOnBoardWithNoRiverKeepsItsDeckLineAndDrawsNoLane() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val window = JournalStore.logicalDayRange(day, zone)
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5),
        )
        snapshotAnswer = coreAnswer(
            onBoard = listOf(
                CoreGooseWire.CoreSubstancesSnapshot.OnBoard(
                    compoundId = "caffeine", activeNowCanonical = 12.5, clearBelowEpochSec = null,
                    displayUnitLabel = "mg", halfLifeHours = 7.25, fractionRemainingInOneHour = 0.42,
                ),
            ),
            riverStartEpochSec = window.first,
            riverEndEpochSec = window.last + 1L,
        )

        val track = tracksFor(day).single { it.compoundId == "caffeine" }
        assertEquals(12.5, track.activeNowCanonical, 0.0)
        assertEquals(0.0, track.peakCanonical, 0.0)
        assertEquals(emptyList<Float>(), track.centralSamples)
        assertEquals("mg", track.unitLabel)
        assertEquals(7.25, requireNotNull(track.halfLifeHours), 0.0)
        assertEquals(0.42f, track.remainingOneHourFraction, 1e-6f)
    }

    /** A refused op leaves no numbers at all: there is no second engine behind the page any more. */
    @Test
    fun inLiveARefusedOpLeavesNoNumbers() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5),
        )
        snapshotAnswer = null

        val model = runBlocking { JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H) }
        assertEquals(emptyList<DosesCurveSeries>(), model.tracks)
        assertNull("a failed call shows no numbers, never a second engine's", model.coreSubstances)
        // And not even the bed headline: with no Core answer the page has no at-bed number and no bed clock to
        // print, so `DosesBedHero` is not drawn at all. A Kotlin number there would sit under an empty deck.
        assertNull("no Kotlin at-bed answer in Live", model.todayCore)
        assertNull(JournalPage.bedHero(JournalSources.fromLive(model, zone)))
    }

    /**
     * The page's samples are the core's river, and its denominator is the river's own peak - not a Kotlin curve, and
     * not the maximum of the samples it happens to have drawn.
     */
    @Test
    fun theTracksSamplesAndPeakAreTheRiversOwn() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val window = JournalStore.logicalDayRange(day, zone)
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5),
        )
        snapshotAnswer = coreAnswer(
            rivers = listOf(
                CoreGooseWire.CoreSubstancesSnapshot.River(
                    compoundId = "caffeine", slot = 3, peakCanonical = 96.0,
                    centralSamples = Float32Samples(floatArrayOf(48f, 24f, 12f)),
                    totalSamples = Float32Samples(floatArrayOf(50f, 25f, 13f)),
                ),
            ),
            onBoard = listOf(
                CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 24.0, null, "mg", 5.5, 0.5),
            ),
            riverStartEpochSec = window.first,
            riverEndEpochSec = window.last + 1L,
        )

        val track = tracksFor(day).single { it.compoundId == "caffeine" }
        assertEquals(listOf(48f, 24f, 12f), track.centralSamples)
        // The river's total-body series, not an uncertainty band around the central one.
        assertEquals(listOf(50f, 25f, 13f), track.totalSamples)
        assertEquals(96.0, track.peakCanonical, 0.0)
        // Normalised against the river's peak, which no sample reaches.
        assertEquals(listOf(0.5f, 0.25f, 0.125f), track.normalizedSamples)
        assertEquals(window.first, track.startEpochSec)
        assertEquals((window.last + 1L - window.first) / 2, track.stepSec)
    }

    /**
     * Sample Mode has no dose file for the store-opening op, so `goose.substancesCore` is its engine: the sample's
     * own rows go in as arguments, the wearer's real store is never opened, and both modes run one
     * `SubstancesSnapshot.build`. The wearer's own compounds travel with the doses, or one would resolve to nothing.
     */
    @Test
    fun inSampleModeTheSwiftEngineAnswersFromTheFixture() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        admission.enterSampleMode(day)
        requireNotNull(
            admission.logSampleDose(
                compoundId = "caffeine", label = "Caffeine", amountMg = 200.0,
                takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val window = JournalStore.logicalDayRange(day, zone)

        var substancesArgs: JSONObject? = null
        CoreGoose.callSeam = { op, args ->
            if (op == CoreGoose.SUBSTANCES_CORE) {
                substancesArgs = JSONObject(args)
                coreAnswer(
                    onBoard = listOf(
                        CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 41.6, null, "mg", 5.5, 0.88),
                    ),
                    riverStartEpochSec = window.first,
                    riverEndEpochSec = window.last + 1L,
                )
            } else {
                null
            }
        }

        val model = JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H)
        val args = requireNotNull(substancesArgs) { "Sample Mode did not call goose.substancesCore" }
        assertTrue("the sample's own doses are the arguments", args.getJSONArray("doses").length() > 0)
        // The custom-compound key itself is pinned on both sides of the wire by
        // `CoreBiohackPkWireTest.substancesCoreArgsCarryTheWearersOwnCompoundsAndOverrides` and its Swift half. It
        // cannot be asserted here: `GooseSampleSandbox.fixtureFor` builds a fresh in-memory store on every call, so
        // the store seeded above is not the one the presenter reads.
        assertTrue("the key is always written", args.has("customCompounds"))
        assertFalse("the sample logged no bedtime today", args.has("bedtimeEpochSec"))
        assertNotNull("the sample page has an answer", model.coreSubstances)
        assertEquals(41.6, model.tracks.single { it.compoundId == "caffeine" }.activeNowCanonical, 0.0)
    }

    /** Live keeps one engine: a refused op is the empty state, never the inputs-based one standing in behind it. */
    @Test
    fun inLiveARefusedOpNeverFallsBackToTheSampleEngine() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5),
        )
        snapshotAnswer = null
        var sawSubstances = false
        CoreGoose.callSeam = { op, _ ->
            if (op == CoreGoose.SUBSTANCES_CORE) sawSubstances = true
            null
        }

        val model = runBlocking { JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H) }
        assertFalse("the live page never calls the sample engine", sawSubstances)
        assertNull(model.coreSubstances)
        assertEquals(emptyList<DosesCurveSeries>(), model.tracks)
    }

    /**
     * "From yesterday": a dose logged before this day's 04:00 whose compound the core still answers for keeps its
     * row. A 100 mg coffee at 09:00 yesterday is still on board this morning, so the row names it and says how long
     * ago it was.
     */
    @Test
    fun aDoseLoggedYesterdayKeepsItsFromYesterdayRow() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val window = JournalStore.logicalDayRange(day, zone)
        val yesterdayMorning = day.minusDays(1).atTime(9, 0).atZone(zone).toEpochSecond()
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-yesterday", "caffeine", "Caffeine", 100.0, yesterdayMorning, 5.5),
        )
        snapshotAnswer = coreAnswer(
            rivers = listOf(
                CoreGooseWire.CoreSubstancesSnapshot.River(
                    compoundId = "caffeine", slot = 3, peakCanonical = 9.1,
                    centralSamples = Float32Samples(floatArrayOf(9.1f, 4.5f)),
                    totalSamples = Float32Samples(floatArrayOf(9.1f, 4.5f)),
                ),
            ),
            onBoard = listOf(
                CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 3.3, null, "mg", 5.5, 0.88),
            ),
            riverStartEpochSec = window.first,
            riverEndEpochSec = window.last + 1L,
        )

        val model = runBlocking { JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H) }
        val carried = model.carriedEntries.single { it.dose.id == "caf-yesterday" }
        assertEquals("From yesterday", carried.subtitle)
    }

    /**
     * The same row when the core drew no river for the compound - its whole-day peak is under the river floor - but
     * still says how much is on board. The deck keeps that line (K-15), and so must the dose that explains it.
     */
    @Test
    fun aCarriedRowSurvivesACompoundThatIsOnBoardWithNoRiver() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val window = JournalStore.logicalDayRange(day, zone)
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-yesterday", "caffeine", "Caffeine", 10.0, day.minusDays(1).atTime(20, 0).atZone(zone).toEpochSecond(), 5.5),
        )
        snapshotAnswer = coreAnswer(
            onBoard = listOf(CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 0.2, null, "mg", 5.5, 0.88)),
            riverStartEpochSec = window.first,
            riverEndEpochSec = window.last + 1L,
        )

        val model = runBlocking { JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H) }
        assertEquals(0.0, model.tracks.single { it.compoundId == "caffeine" }.peakCanonical, 0.0)
        assertEquals("From yesterday", model.carriedEntries.single { it.dose.id == "caf-yesterday" }.subtitle)
    }

    /**
     * The deck's printed half-life and the river under it are the wearer's own, and they are the same number.
     *
     * `goose.substancesCore` - Sample Mode's engine - takes `compoundOverrides` and draws the river with them, but
     * its answer carries no `halfLifeHours` per row (the projection has no such key), so the deck falls back to the
     * spec. That spec is the snapshot's own `allCompounds`, which `resolveAllCompounds` has already applied the
     * override to, so the label cannot disagree with the curve. This pins it with the on-board row the sample
     * engine gives: no half-life of its own.
     */
    @Test
    fun theDecksHalfLifeIsTheWearersOverrideWhenTheAnswerCarriesNone() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val window = JournalStore.logicalDayRange(day, zone)
        val store = BiohackStoreProvider.openOrShut(app)
        store.upsertCompoundOverride(PkCompoundOverride("caffeine", 7.0, "Slow metaboliser"))
        store.logDose(DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5))
        snapshotAnswer = coreAnswer(
            onBoard = listOf(
                // As `CoreSubstancesSnapshot.OnBoard` comes back from the inputs-based op: no unit, no half-life,
                // no hour fraction.
                CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 41.6, null),
            ),
            riverStartEpochSec = window.first,
            riverEndEpochSec = window.last + 1L,
        )

        val track = tracksFor(day).single { it.compoundId == "caffeine" }
        assertEquals(7.0, requireNotNull(track.halfLifeHours), 0.0)
        // And the catalogue's own 5.5 h is never what the deck prints for this wearer.
        assertNotEquals(5.5, requireNotNull(track.halfLifeHours))
    }

    /** A `goose.todayCore` answer for this day, with the bedtime the page must then print and mark. */
    private fun todayCoreAnswer(day: LocalDate, bedtimeEpochSec: Long): String {
        val window = JournalStore.logicalDayRange(day, zone)
        return CoreGooseWire.encode(
            CoreGooseWire.CoreTodaySnapshot(
                dayIso = day.toString(),
                windowStartEpochSec = window.first,
                windowEndEpochSec = window.last + 1L,
                nowEpochSec = window.first,
                bedtimeEpochSec = bedtimeEpochSec,
                channels = emptyList(),
                milestones = emptyList(),
                sleepArc = null,
                caffeineActiveNowMg = 60.0,
                caffeineAtBedtimeMg = 47.0,
                momentumStreakDays = 0,
                momentumMetToday = false,
                momentumMetLast7 = 0,
                dueCheckIns = emptyList(),
                twinLevel = 0,
                twinLifetimeXp = 0L,
                twinUnlockedGearMask = 0L,
                landmarkTiers = emptyList(),
            ),
        ).toString()
    }

    /**
     * One page, one bed clock. The chart's `Bed`, the card's wash and the levels under it all read the page's
     * `bedtimeEpochSec`, and the headline prints the day core's: they are the same instant now. The page used to
     * take last night's measured sleep onset first, which for today is yesterday evening.
     */
    @Test
    fun onePageOnlyEverShowsOneBedClock() {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        // Deliberately not the planned 23:00, so the old expression cannot produce it.
        val coreBedtime = day.atTime(22, 15).atZone(zone).toEpochSecond()
        BiohackStoreProvider.openOrShut(app).logDose(
            DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5),
        )
        CoreGoose.callSeam = { op, _ -> if (op == CoreGoose.TODAY_CORE) todayCoreAnswer(day, coreBedtime) else null }

        val model = runBlocking { JournalPresenter.loadDosesDay(app, day, zone, GoosePkTab.BODY_LOAD_24H) }
        assertEquals(coreBedtime, requireNotNull(model.todayCore).bedtimeEpochSec)
        assertEquals("the page marks the clock the headline prints", coreBedtime, model.bedtimeEpochSec)
        assertEquals(coreBedtime, JournalSources.fromLive(model, zone).bedtimeEpochSec)
        assertEquals(coreBedtime, JournalSources.fromLive(model, zone).dayCore?.bedtimeEpochSec)
        assertNotEquals(JournalStore.plannedBedtimeFor(day, zone), model.bedtimeEpochSec)
    }

    /**
     * The page's snapshot is the one loader's, not a second engine with its own rules. Compared field for field
     * against a loader built the same way over the same store: the compound list, the meals, the day's bedtime, the
     * nocturnal context and the caffeine assessment. The body is the one difference, and it is the intended one -
     * the page hands the loader the resolved body instead of the telemetry's.
     */
    @Test
    fun theDosesDaysSnapshotIsTheLoadersOwn() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val store = BiohackStoreProvider.openOrShut(app)
        store.logDose(DoseEvent("caf-1", "caffeine", "Caffeine", 100.0, day.atTime(9, 0).atZone(zone).toEpochSecond(), 5.5))
        store.logDose(DoseEvent("eth-1", "ethanol", "Ethanol", 14_000.0, day.atTime(19, 0).atZone(zone).toEpochSecond(), 0.0))

        val mine = JournalStore.loadDosesDay(app, day, zone).snapshot24h
        val loaders = PkSnapshotLoader.createOrShut(app).load24hSnapshot(day, zone)

        assertEquals(loaders.curvesByCompoundId.keys, mine.curvesByCompoundId.keys)
        assertEquals(loaders.mealEpochsSec, mine.mealEpochsSec)
        assertEquals(loaders.plannedBedtimeEpochSec, mine.plannedBedtimeEpochSec)
        assertEquals(loaders.windowStartEpochSec, mine.windowStartEpochSec)
        assertEquals(loaders.windowEndEpochSec, mine.windowEndEpochSec)
        assertEquals(loaders.nocturnalNadir, mine.nocturnalNadir)
        assertEquals(loaders.allCompounds.map { it.id }, mine.allCompounds.map { it.id })
        assertEquals(loaders.lookbackDoses.map { it.id }, mine.lookbackDoses.map { it.id })
        assertEquals(loaders.todayDoses.map { it.id }, mine.todayDoses.map { it.id })
        assertEquals(loaders.caffeineBedtime?.base?.residualMgAtBedtime, mine.caffeineBedtime?.base?.residualMgAtBedtime)
        // The one intended difference: the day resolves the body once and hands it to the loader.
        assertEquals("unspecified", mine.bodyContext.sex)
    }

    /**
     * The deleted block hid an assessment below 5 mg while every other surface showed it from 0.5 mg, so the Doses
     * page's own `caffeineBedtime` was blank where the loader's was not. A 100 mg coffee 30 h before this day's
     * bedtime leaves about 2.3 mg (Bateman, `ke = ln2/5.5`, `ka = 5.045777`, `F = 0.99`:
     * `100 x 0.99 x ka/(ka - ke) x e^(-0.126027 x 30)` = 2.32 mg), which the old floor hid and the loader's shows.
     */
    @Test
    fun theFiveMilligramFloorIsGone() = runBlocking {
        val day = GooseSessionClocks.current().capture(zone).logicalDay
        val bedtime = JournalStore.plannedBedtimeFor(day, zone)
        BiohackStoreProvider.openOrShut(app)
            .logDose(DoseEvent("caf-carry", "caffeine", "Caffeine", 100.0, bedtime - 30 * 3_600L, 5.5))

        val assessed = JournalStore.loadDosesDay(app, day, zone).snapshot24h.caffeineBedtime
        assertNotNull("the carry-over assessment is no longer hidden below 5 mg", assessed)
        assertEquals(2.32, requireNotNull(assessed).base.residualMgAtBedtime, 0.05)
        assertEquals(0.0, requireNotNull(assessed).base.totalDailyMg, 0.0)
    }
}
