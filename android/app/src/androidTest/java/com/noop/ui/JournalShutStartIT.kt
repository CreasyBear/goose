package com.noop.ui

import android.content.Context
import android.content.SharedPreferences
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.NoopApplication
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.JournalLetGoException
import com.noop.biohack.JournalOutcome
import com.noop.biohack.JournalResult
import com.noop.biohack.JournalStart
import com.noop.biohack.JournalStep
import com.noop.biohack.V5Journal
import com.noop.core.CoreBackup
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohackException
import com.noop.core.DoseArchive
import com.noop.core.RestoreWayOut
import com.noop.data.GooseStoreGateway
import com.noop.data.StoreFile
import com.noop.data.ToolsAndMoreStore
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.GOOSE_JOURNAL_CARD_TAG
import com.noop.ui.device.GOOSE_RESTORE_CARD_TAG
import com.noop.ui.device.Terms
import com.noop.ui.presenter.GooseIntakeGateway
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * **This test deletes the dose journal of the app it runs in**: `goose_biohack.sqlite`, its `-wal` and `-shm`, and the kept
 * journals in `.goose-pre-migration`. So it refuses first, once, before it touches anything ([refuseWhatIsNotOurs]). It runs
 * only when both are true:
 *  - the app is [TEST_APP_ID], the debug build of the demo flavour;
 *  - each journal in place, the kept ones too, was made by this test and nobody has added a record since, or it holds no row in any
 *    table that a user fills ([USER_TABLES], [mayGo]). The app's own start makes a journal before any test looks, so an empty one is always there.
 *
 * The mark of this test is inside the file and not beside it: a mark beside it would outlive a run that died, and then speak for a
 * journal the app made since.
 *
 * Otherwise no case runs, the class fails with one sentence, and nothing was changed. What an earlier run of this test left is
 * moved to a folder of its own and put back at the end. That is the second line of defence and not the first. Folders that
 * other runs left are never touched. The answers to consent and Setup are put back as well.
 *
 * What it holds: the app starts on a journal that does not open, the card stands in place of the app, and the process lives. It
 * starts past consent and past Setup, because that start goes straight to the main page (`data-05`).
 *
 * Not made here: a full phone (`journalNoSpace`, `schemaUpgradeDiskFull`). Only a real `ENOSPC` reaches it. Fill the data
 * partition until a few hundred KB are free, then start: with a journal of version 5 it is the update that has no room, with
 * one of version 7 the journal itself.
 */
@RunWith(AndroidJUnit4::class)
class JournalShutStartIT {
    @get:Rule
    val compose = createEmptyComposeRule()

    /** Holds the journal's lock from a process of its own: file locks are per process, so one held here would not be seen. */
    private var holder: Process? = null
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun startWithNothing() {
        // Through the provider, so that the core lets go of the file first. It would go on with the deleted one otherwise.
        BiohackStoreProvider.replaceMountedDatabase { clearTheJournal() }
        BiohackStoreProvider.startOver()
    }

    @After
    fun stop() {
        scenario?.close()
        holder?.destroy()
        DoseArchive.clearRecoveryQuarantineForTest()
        NoopApplication.writerAdmissionOrNull(app)?.openStartupBarrier()
        // The card of a restore is the process's too, and it stands before the journal's: every later case would wait for the wrong one.
        runBlocking { RestoreWayOut.look(app) }
        startWithNothing()
    }

    /** A journal of version 5, as app 0.2.1 wrote it, with this test's mark in it, and then [spoil] on it. */
    private fun aJournalThat(spoil: (File) -> Unit = {}) = BiohackStoreProvider.replaceMountedDatabase {
        clearTheJournal()
        V5Journal.write(journal)
        markAsMadeHere(journal)
        spoil(journal)
    }

    private fun journalBytes(): ByteArray = BiohackFileGate.journal.kotlinSide { journal.readBytes() }

    private fun start() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** [title] is the core's own, so that no case passes for another reason than its own. */
    private fun theCardStandsInPlaceOfTheApp(title: String) {
        start()
        waitFor(GOOSE_JOURNAL_CARD_TAG)
        assertEquals(title, BiohackStoreProvider.journalHold.value?.title)
        assertEquals("the app is still alive", Lifecycle.State.RESUMED, scenario?.state)
    }

    private fun waitFor(tag: String, isThere: Boolean = true) = compose.waitUntil(timeoutMillis = 30_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() == isThere
    }

    /** Without it a card that always came would pass every other case. */
    @Test
    fun aGoodJournalOfAnOlderGooseShowsNoCard() {
        aJournalThat()
        start()
        compose.waitUntil(timeoutMillis = 30_000) { BiohackStoreProvider.journalStart.value == JournalStart.Known }
        assertNull(BiohackStoreProvider.journalHold.value?.title)
        waitFor(GOOSE_JOURNAL_CARD_TAG, isThere = false)
        assertEquals("the app is still alive", Lifecycle.State.RESUMED, scenario?.state)
    }

    @Test
    fun aJournalFromANewerGooseShowsTheCard() {
        aJournalThat { write(it, "PRAGMA user_version = 99") }
        theCardStandsInPlaceOfTheApp("Update Goose")
    }

    @Test
    fun aDamagedJournalShowsTheCard() {
        aJournalThat { it.writeBytes(DAMAGED) }
        theCardStandsInPlaceOfTheApp("Journal damaged")
    }

    /**
     * The copy before an update cannot be made: what the copy is kept in is a file and not a folder. This is the **slow**
     * failure, the one an owner's update meets: the open reads the whole journal before it gives up.
     */
    @Test
    fun aJournalWhoseCopyCannotBeMadeShowsTheCard() {
        aJournalThat { kept.writeText(NOT_A_FOLDER) }
        val before = journalBytes()
        theCardStandsInPlaceOfTheApp("Journal not updated")
        assertTrue(BiohackStoreProvider.journalHold.value?.message.orEmpty().contains("the copy did not work"))
        assertArrayEquals("nothing was written to the file", before, journalBytes())
    }

    /** A step of the update cannot run: a table of the next version is already there with another shape, so its index fails. */
    @Test
    fun aJournalWhoseUpdateCannotFinishShowsTheCard() {
        aJournalThat { write(it, "CREATE TABLE pk_stack_recipes (another_shape TEXT)") }
        val before = journalBytes()
        theCardStandsInPlaceOfTheApp("Journal not updated")
        assertTrue(BiohackStoreProvider.journalHold.value?.message.orEmpty().contains("took the update back"))
        assertArrayEquals("the update is taken back whole", before, journalBytes())
    }

    /** `data-28`: Android's own SQLite deletes a file that it finds damaged. */
    @Test
    fun aBackupLeavesADamagedJournalAlone() {
        aJournalThat { it.writeBytes(DAMAGED) }
        theBackupIsMadeWithoutTheDoses("The dose journal did not open: Journal damaged")
    }

    /** `data-20`: its update is for the app, which makes a copy first. */
    @Test
    fun aBackupBeforeTheUpdateLeavesAnOlderJournalAlone() {
        val owner = checkNotNull(NoopApplication.writerAdmissionOrNull(app))
        val generation = owner.currentGeneration()
        aJournalThat()
        val original = journalBytes()
        assertEquals(journal.absolutePath, CoreBiohack.defaultDbPath(app))
        assertEquals(5, journalVersion())
        val older = try {
            CoreBiohack.journalIsOlder(journal.path)
        } catch (failure: CoreBiohackException) {
            val reason = when {
                failure.notAdmitted -> "not admitted"
                failure.hold?.opensByItself == true -> "locked"
                failure.hold != null -> "unreadable"
                else -> "no confirmed answer"
            }
            throw AssertionError(ageFailure(reason, original, generation))
        }
        if (!older) throw AssertionError(ageFailure("negative", original, generation))
        assertArrayEquals("the age probe alone preserves v5", original, journalBytes())
        // Let the exporter acquire its own lease with normal application startup running.
        theBackupIsMadeWithoutTheDoses("Goose had not updated the dose journal yet")
        assertArrayEquals("the age check and export preserve v5", original, journalBytes())
        assertEquals(5, journalVersion())
        assertTrue(kept.listFiles().isNullOrEmpty())
        assertEquals(generation, owner.currentGeneration())
        assertNull(BiohackStoreProvider.journalHold.value)
    }

    private fun journalVersion(): Int = BiohackFileGate.journal.kotlinSide {
        StoreFile.open(journal.path, SQLiteDatabase.OPEN_READONLY).use { it.version }
    }

    // Observe once on failure, without repeating the native probe or requesting a provider open.
    private fun ageFailure(result: String, original: ByteArray, generation: Long) = BiohackFileGate.journal.kotlinSide {
        val bytes = runCatching { journal.readBytes() }.getOrNull()
        val version = runCatching { journalVersion() }.getOrNull()
        val sameGeneration = NoopApplication.writerAdmissionOrNull(app)?.currentGeneration() == generation
        "Expected an older journal, probe=$result, version=$version, bytes=${bytes?.size}, " +
            "unchanged=${bytes?.contentEquals(original)}, kept=${kept.listFiles()?.size ?: 0}, " +
            "sameGeneration=$sameGeneration, start=${BiohackStoreProvider.journalStart.value}"
    }

    @Test
    fun anUpdatedJournalWithAnUnfinishedMealBlocksTheWholeExport() {
        aJournalThat()
        val owner = checkNotNull(NoopApplication.writerAdmissionOrNull(app))
        val generation = owner.currentGeneration()
        val original = journalBytes()
        val before = V5Journal.records(journal)
        assertFalse(runBlocking { GooseStoreGateway.decideJournal(app, deferUpgrade = true) })
        assertArrayEquals("background startup leaves the upgrade to the app", original, journalBytes())
        assertTrue(kept.listFiles().isNullOrEmpty())
        assertTrue(runBlocking { GooseStoreGateway.decideJournal(app) })
        val handle = checkNotNull(BiohackStoreProvider.handleOf(BiohackStoreProvider.openOrShut(app)))
        assertEquals(journal.absolutePath, handle.dbPath)
        assertEquals(generation, handle.generation)
        assertEquals(BiohackStoreProvider.DB_VERSION, journalVersion())
        val copy = checkNotNull(runBlocking { GooseStoreGateway.keptJournals(app) }).rows.single { it.goBack != null }.copy
        assertEquals(5, copy.version)
        assertEquals(before, V5Journal.records(File(copy.path)))
        assertTrue(runBlocking { GooseStoreGateway.decideJournal(app, deferUpgrade = true) })
        val bytes = ByteArrayOutputStream()
        assertEquals(CoreBackup.unfinishedFoodExport, CoreBackup.export(app, bytes))
        assertEquals(0, bytes.size())
        assertEquals(generation, owner.currentGeneration())
        assertNull(BiohackStoreProvider.journalHold.value)
    }

    /** As the daily one runs: no page is open, and nobody has asked for the journal in this process since it was put there. */
    private fun theBackupIsMadeWithoutTheDoses(why: String) {
        val before = journalBytes()
        val backup = File.createTempFile("journal-shut-start-", ".noopbak", app.cacheDir)
        try {
            assertEquals(CoreBackup.Result.DoneWithoutDoses(why), backup.outputStream().use { CoreBackup.export(app, it) })
            assertArrayEquals("nothing was written to the file", before, journalBytes())
            assertEquals(why, CoreBackup.dosesLeftOutOf(app, Uri.fromFile(backup)))
            ZipFile(backup).use { assertNull(it.getEntry(BiohackStoreProvider.DEFAULT_DB_NAME)) }
        } finally {
            backup.delete()
        }
    }

    /** There is no journal file at all to open: a folder stands where it belongs. */
    @Test
    fun aJournalThatCannotBeOpenedAtAllShowsTheCard() {
        BiohackStoreProvider.replaceMountedDatabase {
            clearTheJournal()
            check(journal.mkdirs())
        }
        theCardStandsInPlaceOfTheApp("Journal not opened")
    }

    /**
     * Another process holds the file for longer than the app waits. The card goes by itself once the file is free.
     *
     * It takes the file before this app can open it, while [aJournalThat] still keeps everybody out. All cases run in one process,
     * and a page of the case before can still be reading. Such a reader once opened the journal in the gap: an open one is not in
     * use, and the card never came.
     */
    @Test
    fun aJournalInUseShowsTheCardUntilItIsFree() {
        val sqlite = File("/system/bin/sqlite3")
        assumeTrue("this phone has no sqlite3 to hold the file from another process", sqlite.canExecute())
        aJournalThat {
            val other = ProcessBuilder(sqlite.path, it.path).redirectErrorStream(true).start()
            holder = other
            other.outputStream.write("BEGIN EXCLUSIVE;\nSELECT 'held';\n".toByteArray())
            other.outputStream.flush()
            assertEquals("held", other.inputStream.bufferedReader().readLine())
        }

        val before = journalBytes()
        assertEquals("The dose journal did not open: Journal in use", BiohackStoreProvider.leftOutOfBackup(app))
        assertArrayEquals(before, journalBytes())
        assertTrue(kept.listFiles().isNullOrEmpty())
        assertNull(BiohackStoreProvider.journalHold.value)
        theCardStandsInPlaceOfTheApp("Journal in use")
        checkNotNull(holder).destroy()
        waitFor(GOOSE_JOURNAL_CARD_TAG, isThere = false)
        assertNull(BiohackStoreProvider.journalHold.value?.title)
    }

    /**
     * `data-05` and `data-17`: a restore stopped half way, so the start-up barrier stays closed. It used to end the app after about
     * ten seconds. There is no record of a restore here, which the card says as "your data from before it is not whole".
     */
    @Test
    fun aStartAfterARestoreThatStoppedShowsItsCard() {
        aJournalThat()
        checkNotNull(NoopApplication.writerAdmissionOrNull(app)).closeStartupBarrier()
        DoseArchive.markRecoveryQuarantined()
        start()
        waitFor(GOOSE_RESTORE_CARD_TAG)
        Thread.sleep(15_000)
        assertEquals("the app is still alive", Lifecycle.State.RESUMED, scenario?.state)
        waitFor(GOOSE_RESTORE_CARD_TAG)
    }

    /** `data-05`: a restore in the running app puts an older journal in place. The first that reads it has it opened and updated. */
    @Test
    fun aJournalThatIsReplacedWhileTheAppRunsIsOpenedAgain() {
        aJournalThat()
        BiohackStoreProvider.decide(app)
        aJournalThat()
        assertTrue(runBlocking { whatIsReadBy("dose form") } is JournalResult.Done)
        val version = BiohackFileGate.journal.kotlinSide {
            SQLiteDatabase.openDatabase(journal.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        }
        assertEquals(BiohackStoreProvider.DB_VERSION, version)
    }

    /** The v5 fixture also has a deliberately unreadable dose and an interrupted food edit.
     * These cases need an exportable journal with only the original manually recorded doses. */
    private fun aRestorableJournal() {
        check(checkNotNull(journal.parentFile?.list()).none { it.startsWith(".goose-journal-restore") })
        aJournalThat {
            write(it, "DELETE FROM dose_logs WHERE id IN ('dose-unreadable', 'dose-food')")
            write(it, "DELETE FROM pk_intake_recovery WHERE id = 'food_sync_1'")
        }
    }

    @Test
    fun aCheckedBackupReplacesAShutJournalOnceAndWaitsForOpen() = runBlocking {
        val owner = checkNotNull(NoopApplication.writerAdmissionOrNull(app))
        val before = owner.currentGeneration()
        aRestorableJournal()
        val doses = BiohackStoreProvider.openOrShut(app).listAllDoses().map { it.id }.toSet()
        assertTrue(doses.isNotEmpty())
        val archive = File.createTempFile("journal-restore-", ".noopbak", app.cacheDir)
        try {
            assertEquals(CoreBackup.Result.Done, archive.outputStream().use { CoreBackup.export(app, it) })
            aJournalThat { it.writeBytes(DAMAGED) }
            BiohackStoreProvider.decide(app)
            val hold = checkNotNull(BiohackStoreProvider.journalHold.value)
            val choose = JournalStep.Check(Uri.fromFile(archive))
            val declined = GooseStoreGateway.journalWayOut(app, choose) as JournalOutcome.Offer
            assertEquals(JournalOutcome.StillShut, GooseStoreGateway.journalWayOut(app, JournalStep.Cancel(declined)))
            val checked = GooseStoreGateway.journalWayOut(app, choose) as JournalOutcome.Offer
            assertTrue(GooseStoreGateway.journalWayOut(app, JournalStep.Restore(declined)) is JournalOutcome.Said)
            assertArrayEquals(DAMAGED, journalBytes())
            assertEquals(before, owner.currentGeneration())
            val restore = JournalStep.Restore(checked)
            val restored = GooseStoreGateway.journalWayOut(app, restore) as JournalOutcome.Restored
            assertEquals(hold, BiohackStoreProvider.journalHold.value)
            assertEquals(restored.done, GooseStoreGateway.restoredJournalFlow().value)
            assertTrue(GooseStoreGateway.journalWayOut(app, restore) is JournalOutcome.Said)
            assertEquals(before + 1, owner.currentGeneration())
            assertEquals(JournalOutcome.Opened, GooseStoreGateway.journalWayOut(app, JournalStep.Open))
            assertNull(BiohackStoreProvider.journalHold.value)
            assertNull(GooseStoreGateway.restoredJournalFlow().value)
            assertEquals(doses, BiohackStoreProvider.openOrShut(app).listAllDoses().map { it.id }.toSet())
        } finally {
            archive.delete()
        }
    }

    @Test
    fun goingBackToAKeptJournalRetiresTheMountedHandleAndOnlyTheShownOfferCanReplaceIt() = runBlocking {
        aRestorableJournal()
        val mounted = BiohackStoreProvider.openOrShut(app)
        val owner = checkNotNull(NoopApplication.writerAdmissionOrNull(app))
        val before = owner.currentGeneration()
        val kept = checkNotNull(GooseStoreGateway.keptJournals(app)).rows.first { it.goBack != null }
        // Only the pre-migration copy still contains this fixture row.
        assertTrue(mounted.deleteDose("dose-scoops"))
        val choose = JournalStep.CheckKept(kept.copy.path)
        val first = GooseStoreGateway.journalWayOut(app, choose) as JournalOutcome.Offer
        val second = GooseStoreGateway.journalWayOut(app, choose) as JournalOutcome.Offer
        assertTrue(GooseStoreGateway.journalWayOut(app, JournalStep.Cancel(first)) is JournalOutcome.Said)
        assertTrue(GooseStoreGateway.journalWayOut(app, JournalStep.Restore(first)) is JournalOutcome.Said)
        assertEquals(before, owner.currentGeneration())
        assertNull(mounted.getDoseById("dose-scoops"))
        assertTrue(GooseStoreGateway.journalWayOut(app, JournalStep.Restore(second)) is JournalOutcome.Restored)
        assertEquals(before + 1, owner.currentGeneration())
        assertTrue(runCatching { mounted.recentDoses(1) }.exceptionOrNull() is JournalLetGoException)
        val fresh = BiohackStoreProvider.openOrShut(app)
        assertEquals(before + 1, checkNotNull(BiohackStoreProvider.handleOf(fresh)).generation)
        assertEquals("dose-scoops", fresh.getDoseById("dose-scoops")?.id)
    }

    // Use the day recorded in the v5 fixture. The dose window is date-bounded, the evidence list
    // is not, and the metabolic read looks up exactly one day by key.
    private fun experimentDay(): JournalResult<ToolsAndMoreStore.RealExperimentDayRaw> = runBlocking {
        val day = LocalDate.of(2026, 12, 5)
        val zone = ZoneOffset.UTC
        val window = day.atStartOfDay(zone).toEpochSecond() until day.plusDays(1).atStartOfDay(zone).toEpochSecond()
        ToolsAndMoreStore.loadRealExperimentDayRaw(app, day, day.toString(), window, Mutex(), zone)
    }

    @Test
    fun anUnreadableFindingIsOmittedFromTheListButRemainsInTheFile() {
        aJournalThat()
        val owner = checkNotNull(NoopApplication.writerAdmissionOrNull(app))
        val generation = owner.currentGeneration()
        val before = checkNotNull(experimentDay().orNull()).journal
        assertEquals(listOf("E-1"), before.evidence.map { it.evidenceId })
        assertEquals("2026-12-05", before.metabolicLog?.date)
        assertTrue(before.doses.any { it.id == "stack-a" })
        val handle = checkNotNull(BiohackStoreProvider.handleOf(BiohackStoreProvider.openOrShut(app)))
        assertEquals(journal.absolutePath, handle.dbPath)
        assertEquals(generation, handle.generation)
        assertEquals(BiohackStoreProvider.DB_VERSION, journalVersion())
        BiohackFileGate.journal.kotlinSide {
            write(journal, "UPDATE evidence_ledger SET payload = 'cut off' WHERE id = 'E-1'")
        }
        val damaged = V5Journal.records(journal).getValue("evidence_ledger")
        assertEquals("text cut off", damaged.getValue("text E-1").getValue("payload"))
        val after = checkNotNull(experimentDay().orNull()).journal
        assertTrue(after.evidence.isEmpty())
        assertEquals(before.doses.map { it.id }, after.doses.map { it.id })
        assertEquals(damaged, V5Journal.records(journal).getValue("evidence_ledger"))
        assertEquals(generation, owner.currentGeneration())
        assertNull(BiohackStoreProvider.journalHold.value)
    }

    /** `data-18`: a record that cannot be read fails its own read and nothing else. The journal is open, so no card comes. */
    @Test
    fun aReadThatFailsInAnOpenJournalShowsNoCard() {
        aJournalThat { write(it, "UPDATE metabolic_logs SET payload = 'cut off' WHERE id = '2026-12-05'") }
        val damaged = V5Journal.records(journal).getValue("metabolic_logs")
        assertEquals("text cut off", damaged.getValue("text 2026-12-05").getValue("payload"))
        assertEquals(JournalResult.Failed, experimentDay())
        assertNull(BiohackStoreProvider.journalHold.value?.title)
        assertTrue(runBlocking { whatIsReadBy("dose form") } is JournalResult.Done)
        assertEquals(damaged, V5Journal.records(journal).getValue("metabolic_logs"))
        start()
        waitFor(GOOSE_JOURNAL_CARD_TAG, isThere = false)
        assertEquals("the app is still alive", Lifecycle.State.RESUMED, scenario?.state)
    }

    /**
     * The journal opened, and its file is damaged later in the run, once the core has let go of it. The first error a read then
     * gets can be one that nobody named (`data-16`). Each reader hears that the journal is shut, none throws, and the card has its words.
     */
    @Test
    fun aJournalThatStopsOpeningLaterIsAnsweredWhereItIsRead() {
        for (name in listOf("undos", "dose form", "experiments", "bloodwork")) {
            startWithNothing()
            aJournalThat()
            BiohackStoreProvider.decide(app)
            assertNull(name, BiohackStoreProvider.journalHold.value?.title)

            // Past the provider, which forgets what it knew when it replaces the file itself. This side of the gate has the core
            // let go of the file first, as a backup does.
            BiohackFileGate.journal.kotlinSide {
                clearTheJournal()
                journal.writeBytes(DAMAGED)
            }
            assertEquals(name, JournalResult.Shut, runBlocking { whatIsReadBy(name) })
            assertEquals(name, "Journal damaged", BiohackStoreProvider.journalHold.value?.title)
        }
    }

    private suspend fun whatIsReadBy(name: String): JournalResult<Any> {
        val today = LocalDate.now()
        return when (name) {
            "undos" -> GooseIntakeGateway.readPendingRecoveryReceipts(app)
            "dose form" -> GooseIntakeGateway.loadDoseLoggerSnapshot(app, today, today.toString(), ZoneId.systemDefault())
            "experiments" -> ToolsAndMoreStore.loadRealExperimentDayRaw(
                app, today, today.toString(), 0L..Instant.now().epochSecond, Mutex(),
            )
            else -> ToolsAndMoreStore.loadUnifiedBloodworkSnapshot(app, (app as NoopApplication).repository, "none", today)
        }
    }

    private companion object {
        /** `io.github.creasybear.goose` with `.demo` (the flavour) and `.debug` (the build type). */
        const val TEST_APP_ID = "io.github.creasybear.goose.demo.debug"

        /**
         * A table that only this test makes, with how many rows each table had then. An update of the journal leaves it where it is.
         * A run that died can leave its journal to somebody who then records doses in it. There are more rows then, and it stays.
         */
        const val MARK = "journal_shut_start_it"

        /** What a user puts into a journal, by its tables. One row in any of them, and the journal stays. */
        val USER_TABLES = setOf(
            "stack_items", "dose_logs", "trials", "evidence_ledger", "metabolic_logs", "sailing_sessions", "biomarker_panels",
            "pk_custom_compounds", "pk_compound_overrides", "pk_dose_schedules", "pk_schedule_steps", "pk_dose_notes",
            "pk_food_suppressions", "pk_presets", "pk_inventory", "pk_inventory_lots", "pk_intake_recovery", "pk_dose_captures",
            "pk_stack_recipes", "pk_programs", "pk_custom_behaviours", "pk_undo",
        )

        /** What the app and SQLite write by themselves: the goose, the places of the compounds, Android's own table. */
        val OWN_TABLES = setOf("goose_twin_state", "android_metadata", "sqlite_sequence")
        const val NOT_A_FOLDER = "JournalShutStartIT: not a folder"
        val DAMAGED = ByteArray(4_096) { 0x41 }

        val app: Context = ApplicationProvider.getApplicationContext()
        val journal: File = app.getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME)
        val kept = File(journal.parentFile, ".goose-pre-migration")

        /** What an earlier run of this test left, for as long as this run lasts. Null until this run may touch anything. */
        var saved: File? = null
        var answersBefore: Map<String, Any?> = emptyMap()

        @BeforeClass
        @JvmStatic
        fun refuseWhatIsNotOurs() {
            check(app.packageName == TEST_APP_ID) {
                "This test deletes the dose journal of the app it runs in, so it runs only in $TEST_APP_ID and not in " +
                    "${app.packageName}. Nothing was changed."
            }
            // On this side of the gate, so that the core lets go of the file first and nobody writes to it meanwhile.
            saved = BiohackFileGate.journal.kotlinSide {
                val stays = inPlace().firstOrNull { !mayGo(it) }
                check(stays == null) {
                    "${stays?.path} holds records that this test did not make, so it does not run. Nothing was changed. Clear the data " +
                        "of $TEST_APP_ID if they may go."
                }
                File(app.filesDir, "journal-shut-start-it-${System.currentTimeMillis()}").apply {
                    check(mkdirs())
                    for (file in listOf(journal, wal(), shm(), kept)) if (file.exists()) file.copyRecursively(File(this, file.name))
                }
            }
            // Past consent and past Setup: this is the start that goes straight to the main page.
            val prefs = NoopPrefs.of(app)
            val before = prefs.all.toMap()
            NoopPrefs.commitConsent(prefs, Terms.CURRENT_VERSION, Instant.now())
            NoopPrefs.commitOnboardingCompleted(prefs, AppChangelog.CURRENT_VERSION)
            answersBefore = prefs.all.keys.filter { prefs.all[it] != before[it] }.associateWith { before[it] }
        }

        @AfterClass
        @JvmStatic
        fun putBack() {
            // Null when this run refused: it has touched nothing, and has nothing to put back.
            val folder = saved ?: return
            BiohackStoreProvider.replaceMountedDatabase {
                clearTheJournal()
                for (file in folder.listFiles().orEmpty()) file.copyRecursively(File(journal.parentFile, file.name))
            }
            folder.deleteRecursively()
            BiohackStoreProvider.startOver()
            NoopPrefs.of(app).edit().apply { answersBefore.forEach { (key, value) -> putBack(key, value) } }.commit()
        }

        private fun SharedPreferences.Editor.putBack(key: String, value: Any?) {
            when (value) {
                is Boolean -> putBoolean(key, value)
                is String -> putString(key, value)
                else -> remove(key)
            }
        }

        private fun wal() = File(journal.path + "-wal")
        private fun shm() = File(journal.path + "-shm")

        /** Every journal that [clearTheJournal] would delete. A kept one is listed by itself. */
        private fun inPlace(): List<File> =
            listOf(if (journal.exists()) journal else wal()).filter { it.exists() } +
                if (kept.isDirectory) kept.listFiles().orEmpty().toList() else listOf(kept).filter { it.exists() }

        /**
         * Whether this test made [file], or it is a journal without one row in any table that a user fills. A table that neither
         * [USER_TABLES] nor [OWN_TABLES] names counts as a user's. It looks at a copy, because opening a journal can already change it.
         */
        private fun mayGo(file: File): Boolean {
            if (file.isDirectory) return file.list().orEmpty().isEmpty()
            if (file.length() == DAMAGED.size.toLong() && file.readBytes().contentEquals(DAMAGED)) return true
            if (file.length() == NOT_A_FOLDER.length.toLong() && file.readText() == NOT_A_FOLDER) return true
            val look = File(app.cacheDir, "journal-shut-start-it-look").apply { deleteRecursively(); check(mkdirs()) }
            return try {
                val copy = file.copyTo(File(look, "look.sqlite"))
                val log = File(file.path + "-wal")
                if (log.isFile) log.copyTo(File(look, "look.sqlite-wal"))
                SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use {
                        buildSet { while (it.moveToNext()) add(it.getString(0)) }
                    }
                    val isAJournal = tables.containsAll(listOf("dose_logs", "stack_items"))
                    if (MARK in tables) !hasMoreThanWasMade(db) else isAJournal && tables.filter { it in USER_TABLES || it !in OWN_TABLES }.all { table ->
                        db.rawQuery("SELECT 1 FROM \"$table\" LIMIT 1", null).use { !it.moveToFirst() }
                    }
                }
            } catch (_: android.database.SQLException) {
                false
            } finally {
                look.deleteRecursively()
            }
        }

        private fun markAsMadeHere(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TABLE $MARK (of_table TEXT, rows_made INTEGER)")
            val there = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use {
                buildSet { while (it.moveToNext()) add(it.getString(0)) }
            }
            for (table in USER_TABLES intersect there) db.execSQL("INSERT INTO $MARK SELECT '$table', COUNT(*) FROM $table")
        }

        private fun hasMoreThanWasMade(db: SQLiteDatabase): Boolean {
            val made = db.rawQuery("SELECT of_table, rows_made FROM $MARK", null).use {
                buildMap { while (it.moveToNext()) put(it.getString(0), it.getLong(1)) }
            }
            return made.isEmpty() || made.any { (table, rows) -> DatabaseUtils.queryNumEntries(db, table) > rows }
        }

        fun clearTheJournal() {
            for (file in listOf(journal, wal(), shm(), kept)) file.deleteRecursively()
            journal.parentFile?.mkdirs()
        }

        fun write(file: File, sql: String) {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL(sql) }
        }
    }
}
