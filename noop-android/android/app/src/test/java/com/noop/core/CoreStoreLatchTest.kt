package com.noop.core

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.ProcessWriterAdmission
import com.noop.data.DataBackup
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.CoreStoreRestartSurface
import com.noop.ui.device.GooseArchiveCopy
import com.noop.ui.device.coreStoreRestartCopy
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Once `noop-core.sqlite` may have been replaced under the core's open session, nothing writes to the core and the app shows
 * nothing but a restart: the latch as a type, where each path sets it, the write routes it closes, and the surface.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoreStoreLatchTest {
    @get:Rule val compose = createComposeRule()

    private val context get() = RuntimeEnvironment.getApplication()
    private val process get() = CoreStoreLatch.process

    @Before
    fun clean() {
        DoseArchive.clearRecoveryQuarantineForTest()
        CoreStoreFile.file(context).parentFile?.mkdirs()
    }

    @After
    fun reopen() {
        process.resetForTest()
        CoreRuntime.resetScopeForTest()
    }

    // ---- The latch as a type ----

    @Test
    fun writesAreRefusedFromBeforeTheCoresRestoreAndOnlyAnUntouchedStoreReopens() {
        for ((line, untouched) in listOf(
            "failed:damaged" to true, "failed:importFailed:disk" to true, "failed:noSession" to true, "tooLarge:noop-backup.sqlite" to true,
            "imported" to false, "failed:copyFailedKept" to false, "failed:postRestoreRolledBack" to false, "failed:something new" to false,
            null to false,
        )) {
            val latch = CoreStoreLatch()
            val during = AtomicReference<CoreStoreLatch.State>()
            val answer = latch.aroundCoreRestore {
                during.set(latch.state.value)
                assertTrue("refused during the call", latch.refusesWrites)
                line
            }
            assertEquals(line, answer)
            assertEquals(CoreStoreLatch.State.Restoring, during.get())
            if (untouched) {
                assertEquals("$line: nothing moved, nothing latched", CoreStoreLatch.State.Open, latch.state.value)
                assertFalse(latch.refusesWrites)
            } else {
                assertEquals("$line", CoreStoreLatch.State.Replaced(null), latch.state.value)
            }
        }
        val crashed = CoreStoreLatch()
        assertThrows(IllegalStateException::class.java) { crashed.aroundCoreRestore { error("JNI died") } }
        assertTrue("a call that threw may have swapped: fail closed", crashed.replaced)
    }

    @Test
    fun nothingClearsASetLatchAndTheOutcomeOnlyGetsMoreSpecific() {
        val latch = CoreStoreLatch()
        latch.settle(CoreStoreLatch.Outcome.RESTORED)
        assertEquals("settling an open latch changes nothing", CoreStoreLatch.State.Open, latch.state.value)
        latch.replacing()
        latch.aroundCoreRestore { "failed:damaged" }
        assertEquals("a later untouched restore does not reopen it", CoreStoreLatch.State.Replaced(null), latch.state.value)
        latch.settle(CoreStoreLatch.Outcome.RESTORED)
        latch.settle(CoreStoreLatch.Outcome.ROLLED_BACK)
        assertEquals(CoreStoreLatch.State.Replaced(CoreStoreLatch.Outcome.ROLLED_BACK), latch.state.value)
        latch.settle(CoreStoreLatch.Outcome.RESTORED)
        assertEquals("restored never hides a rollback", CoreStoreLatch.State.Replaced(CoreStoreLatch.Outcome.ROLLED_BACK), latch.state.value)
        latch.replacing()
        assertTrue(latch.replaced && latch.refusesWrites)
    }

    @Test
    fun theCoresRestoreCallGoesThroughTheProcessLatch() {
        // No native core in a JVM test: the call throws inside the latch, which therefore ends set.
        assertThrows(Throwable::class.java) { CoreRuntime.importBackup("/nowhere.noopbak", context.cacheDir.path, false) }
        assertTrue(process.replaced)
    }

    @Test
    fun closingTheLatchWaitsForEveryWriteAlreadyRunningThenForWhatTheCoreAccepted() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val latch = CoreStoreLatch { events += "core banked what it accepted" }
        val writing = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val writer = Thread {
            latch.write({ events += "refused" }) {
                events += "write started"
                writing.countDown()
                finish.await()
                events += "write finished"
            }
        }.apply { start() }
        assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val closer = Thread { latch.replacing(); events += "closed" }.apply { start() }
        // Wait, by observation, until the closer is parked on the latch: the state is already set, the write still runs.
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (closer.state != Thread.State.WAITING) {
            check(System.nanoTime() < deadline) { "the closer never waited (state ${closer.state})" }
            Thread.yield()
        }
        assertTrue("no write passes once the state is set", latch.refusesWrites)
        assertEquals("a new write is refused at once", "refused", latch.write({ "refused" }) { "ran" })
        assertEquals(1, latch.writesInFlight)
        assertFalse("closed" in events)
        finish.countDown()
        writer.join(5_000)
        closer.join(5_000)
        assertEquals(listOf("write started", "write finished", "core banked what it accepted", "closed"), events.toList())
        assertEquals(0, latch.writesInFlight)
    }

    @Test
    fun aWriteThatClosesTheLatchItselfDoesNotWaitForItself() {
        val latch = CoreStoreLatch()
        val done = AtomicReference<Boolean>()
        Thread { latch.write({ false }) { latch.replacing(); true }.also(done::set) }.apply { start(); join(5_000) }
        assertEquals(true, done.get())
        assertTrue(latch.replaced)
    }

    @Test
    fun theRestoreClosesTheLatchBeforeItTakesTheRollbackImageAndReopensItWhenNothingWasSwapped() {
        database(CoreStoreFile.file(context))
        val archive = java.io.ByteArrayOutputStream().use { bytes ->
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("noop.sqlite"))
                zip.write("not a database".toByteArray())
                zip.closeEntry()
            }
            bytes.toByteArray()
        }
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val result = CoreBackup.restore(
            context = context,
            input = java.io.ByteArrayInputStream(archive),
            allowOversize = true,
            captureRollback = { seen += "image ${process.state.value}"; DoseArchive.captureRollbackSnapshot(it) },
            replaceCore = { _, _, _ -> seen += "core ${process.state.value}"; "failed:damaged" },
        )
        assertTrue(result is CoreBackup.Result.Failed)
        assertEquals(listOf("image ${CoreStoreLatch.State.Restoring}", "core ${CoreStoreLatch.State.Restoring}"), seen.toList())
        assertEquals("nothing was swapped: writes resume", CoreStoreLatch.State.Open, process.state.value)

        // An image that cannot be taken ends the restore, and the latch opens again.
        seen.clear()
        CoreBackup.restore(
            context = context,
            input = java.io.ByteArrayInputStream(archive),
            allowOversize = true,
            captureRollback = { seen += "image ${process.state.value}"; throw java.io.IOException("disk full") },
            replaceCore = { _, _, _ -> error("never reached") },
        )
        assertEquals(listOf("image ${CoreStoreLatch.State.Restoring}"), seen.toList())
        assertEquals(CoreStoreLatch.State.Open, process.state.value)
    }

    @Test
    fun theDebugFaultTurnsTheNextSwappedRestoreIntoARollback() {
        // The hook is honoured only in debug builds (CoreBackup: takeIf { BuildConfig.DEBUG }), on purpose: release
        // ignores it. Under a release unit-test task this test has nothing to test, so it is skipped, not failed.
        org.junit.Assume.assumeTrue(com.noop.BuildConfig.DEBUG)
        database(CoreStoreFile.file(context))
        val archive = java.io.ByteArrayOutputStream().use { bytes ->
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("noop.sqlite"))
                zip.write("stand-in".toByteArray())
                zip.closeEntry()
            }
            bytes.toByteArray()
        }
        // What the debug receiver arms (RestoreFaultReceiver): the core's "imported" becomes a copy failure after the swap.
        CoreBackup.afterCoreRestoreForTest = { answer ->
            CoreBackup.afterCoreRestoreForTest = null
            if (answer == "imported") "failed:copyFailedKept" else answer
        }
        try {
            var rolledBack = false
            val result = CoreBackup.restore(
                context = context,
                input = java.io.ByteArrayInputStream(archive),
                allowOversize = true,
                replaceCore = { _, _, _ -> "imported" },
                rollback = { rolledBack = true; true },
            )
            assertTrue(rolledBack)
            assertTrue((result as CoreBackup.Result.Failed).why.contains("rolled back"))
            assertNull("one shot", CoreBackup.afterCoreRestoreForTest)
        } finally {
            CoreBackup.afterCoreRestoreForTest = null
        }
    }

    @Test
    fun aRestoreReopensOnlyTheLatchItClosedSoASecondRestoreKeepsItsOwn() {
        database(CoreStoreFile.file(context))
        val archive = java.io.ByteArrayOutputStream().use { bytes ->
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("noop.sqlite"))
                zip.write("not a database".toByteArray())
                zip.closeEntry()
            }
            bytes.toByteArray()
        }
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val firstInCore = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        fun restore(name: String, inCore: () -> Unit) = CoreBackup.restore(
            context = context,
            input = java.io.ByteArrayInputStream(archive),
            allowOversize = true,
            writerAdmission = null, // not admitted: only the journal write lock orders the two
            captureRollback = { seen += "$name image ${process.state.value}"; DoseArchive.captureRollbackSnapshot(it) },
            replaceCore = { _, _, _ -> seen += "$name core ${process.state.value}"; inCore(); "failed:damaged" },
        )
        val first = Thread { restore("first") { firstInCore.countDown(); releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS) } }
            .apply { start() }
        assertTrue(firstInCore.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread { restore("second") {} }.apply { start() }
        // The second waits on the journal write lock (observed, not slept for) while the first is inside the core.
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (second.state != Thread.State.WAITING && second.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < deadline) { "the second restore never waited (state ${second.state})" }
            Thread.yield()
        }
        releaseFirst.countDown()
        first.join(5_000)
        second.join(5_000)
        val restoring = CoreStoreLatch.State.Restoring
        assertEquals(
            "the first's end reopened only its own latch; the second closed its own before its image",
            listOf("first image $restoring", "first core $restoring", "second image $restoring", "second core $restoring"),
            seen.toList(),
        )
        assertEquals(CoreStoreLatch.State.Open, process.state.value)
    }

    @Test
    fun onlyTheCallThatClosedTheLatchReopensIt() {
        val latch = CoreStoreLatch()
        assertEquals("the first call closes it", CoreStoreLatch.Begin.CLOSED, latch.beginRestore())
        assertEquals("a second call finds it closed and must not reopen it", CoreStoreLatch.Begin.ALREADY_CLOSED, latch.beginRestore())
        // The core's call inside a restore that already closed the latch leaves the reopening to that restore.
        latch.aroundCoreRestore { "failed:damaged" }
        assertEquals(CoreStoreLatch.State.Restoring, latch.state.value)
        latch.endRestore()
        assertEquals(CoreStoreLatch.State.Open, latch.state.value)
    }

    @Test
    fun aWriteThatOutlastsTheBoundReopensTheLatchWithoutBanking() {
        var banked = 0
        val latch = CoreStoreLatch { banked++ }
        val writing = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val written = AtomicReference<String>()
        val writer = Thread {
            written.set(latch.write({ "refused" }) {
                writing.countDown()
                finish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                "written"
            })
        }.apply { start() }
        assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // The write is held until after the bound (it waits on `finish`), so the outcome does not depend on timing.
        val begin = latch.beginRestore(waitForWritesNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50))
        assertEquals(CoreStoreLatch.Begin.BUSY, begin)
        assertEquals("the closer set it back to open", CoreStoreLatch.State.Open, latch.state.value)
        assertEquals("no banking after a timeout", 0, banked)
        assertEquals("a new write passes", "passes", latch.write({ "refused" }) { "passes" })
        finish.countDown()
        writer.join(5_000)
        assertEquals("the write in flight finished normally", "written", written.get())
        assertEquals(CoreStoreLatch.Begin.CLOSED, latch.beginRestore())
        assertEquals(1, banked)
        assertEquals(CoreStoreLatch.State.Restoring, latch.state.value)
        // One info line per close, in the format the gate reads (no path, no user data).
        val lines = org.robolectric.shadows.ShadowLog.getLogsForTag(CoreStoreLatch.LOG_TAG)
            .filter { it.type == android.util.Log.INFO }.map { it.msg }
        val format = Regex("(closed|timeout) state=(Open|Restoring|Replaced) waited=\\d+ waitMs=\\d+ bankMs=\\d+")
        assertTrue(lines.toString(), lines.all { format.matches(it) })
        assertTrue(lines.toString(), lines.any { it.startsWith("timeout state=Open waited=1 ") && it.endsWith(" bankMs=0") })
        assertTrue(lines.toString(), lines.any { it.startsWith("closed state=Restoring waited=0 ") })
    }

    @Test
    fun aRestoreThatFindsAWriteStillRunningStopsBeforeTouchingAnything() {
        database(CoreStoreFile.file(context))
        val archive = java.io.ByteArrayOutputStream().use { bytes ->
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("noop.sqlite"))
                zip.write("stand-in".toByteArray())
                zip.closeEntry()
            }
            bytes.toByteArray()
        }
        val writing = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val writer = Thread {
            process.write({ Unit }) { writing.countDown(); finish.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        }.apply { start() }
        assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val touched = Collections.synchronizedList(mutableListOf<String>())
        try {
            val result = CoreBackup.restore(
                context = context,
                input = java.io.ByteArrayInputStream(archive),
                allowOversize = true,
                captureRollback = { touched += "image"; DoseArchive.captureRollbackSnapshot(it) },
                replaceCore = { _, _, _ -> touched += "core"; "imported" },
                rollback = { touched += "rollback"; true },
                writesBoundNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50),
            )
            assertEquals(CoreBackup.Result.Failed(CoreBackup.BUSY_REFUSAL), result)
            assertTrue("no image, no swap, no rollback", touched.isEmpty())
            assertEquals(CoreStoreLatch.State.Open, process.state.value)
            assertFalse(DoseArchive.hasArmedRollback(context))
            assertEquals(GooseArchiveCopy.BUSY, com.noop.ui.device.gooseRestoreFailure(DataBackup.importFailure(CoreBackup.BUSY_REFUSAL)).copy)
        } finally {
            finish.countDown()
            writer.join(5_000)
        }
    }

    // ---- Each path sets it before the first byte moves ----

    private fun database(file: File, body: (SQLiteDatabase) -> Unit = {}) {
        file.parentFile?.mkdirs()
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS probe (id INTEGER PRIMARY KEY)")
            body(db)
        }
    }

    @Test
    fun theRollbackSetsTheLatchBeforeItTouchesTheCoreFileWhileTheCoreRuns() {
        val live = CoreStoreFile.file(context)
        database(live)
        DoseArchive.captureRollbackSnapshot(context)
        File(live.path + "-wal").writeText("the core's wal")
        CoreRuntime.resetScopeForTest(started = true)
        val order = Collections.synchronizedList(mutableListOf<String>())
        assertEquals(CoreStoreLatch.State.Open, process.state.value)
        val recovered = DoseArchive.rollbackToAllOld(
            context,
            // Every touch of the core's files, in order: the latch must already be set at the first one.
            deleteCoreFile = { file ->
                order += "delete ${file.name.substringAfterLast('.')} latched=${process.replaced}"
                java.nio.file.Files.deleteIfExists(file.toPath())
            },
            replaceCoreFile = { src, dest ->
                order += "replace latched=${process.replaced}"
                src.copyTo(dest, overwrite = true)
            },
            remountJournal = { it() },
            verifyCore = { order += "verify" },
            verifyJournal = {},
        )
        assertTrue(recovered)
        assertEquals("delete sqlite-wal latched=true", order.first())
        assertTrue("every touch came after the latch", order.filter { "latched" in it }.all { it.endsWith("latched=true") })
        assertFalse("the core's wal went after the latch was set", File(live.path + "-wal").exists())
        assertTrue(order.indexOf("replace latched=true") in 1 until order.indexOf("verify"))
        assertEquals(CoreStoreLatch.State.Replaced(CoreStoreLatch.Outcome.ROLLED_BACK), process.state.value)
    }

    @Test
    fun aRollbackThatFailsAfterTheFilesMovedNeverSaysThePreviousDataWasPutBack() {
        val live = CoreStoreFile.file(context)
        database(live)
        DoseArchive.captureRollbackSnapshot(context)
        CoreRuntime.resetScopeForTest(started = true)
        val recovered = DoseArchive.rollbackToAllOld(
            context,
            remountJournal = { it() },
            verifyCore = {},
            verifyJournal = {},
            retirePending = { throw java.io.IOException("cannot retire") },
        )
        assertFalse(recovered)
        assertEquals("the outcome stays unknown", CoreStoreLatch.State.Replaced(null), process.state.value)
    }

    @Test
    fun beforeTheCoreSessionStartsAReplaceNeedsNoRestart() {
        val live = CoreStoreFile.file(context)
        database(live)
        DoseArchive.captureRollbackSnapshot(context)
        // Start-up recovery: the core's session has not opened the store, so nothing holds the old file.
        assertTrue(DoseArchive.rollbackToAllOld(context, remountJournal = { it() }, verifyJournal = {}))
        assertEquals(CoreStoreLatch.State.Open, process.state.value)
    }

    @Test
    fun theCommittedRestoreRepairSetsTheLatchBeforeItReplacesTheCoreFile() {
        val live = CoreStoreFile.file(context)
        database(live)
        DoseArchive.captureRollbackSnapshot(context)
        val opId = checkNotNull(DoseArchive.armedOperationId(context))
        val pending = DoseArchive.pending(context).apply { mkdirs() }
        DoseArchive.bindPreparedPair(context, opId)
        database(File(pending, DoseArchive.PREPARED)) { it.execSQL("INSERT INTO probe (id) VALUES (3)") }
        val journal = File(pending, "restored-extras/${com.noop.biohack.BiohackStoreProvider.DEFAULT_DB_NAME}")
        database(journal) { db ->
            db.execSQL("CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.version = 6
        }
        File(pending, DoseArchive.SWAP_MARKER).writeText(CoreBackup.digest(journal))
        DoseArchive.markRestoreCommitted(context, expectedOperationId = opId)
        live.writeBytes(ByteArray(64)) // the live pair fails verification, so the repair runs
        CoreRuntime.resetScopeForTest(started = true)
        val latchedAtSwap = AtomicReference<Boolean>()
        val swaps = Collections.synchronizedList(mutableListOf<String>())
        DoseArchive.finishCommittedRestore(
            context,
            remountJournal = { block -> swaps += "journal"; block() },
            // The repair's first touch of the core's files is this replace.
            replaceCoreFile = { src, dest ->
                latchedAtSwap.set(process.replaced)
                swaps += "core"
                java.nio.file.Files.deleteIfExists(File(dest.path + "-wal").toPath())
                src.copyTo(dest, overwrite = true)
            },
        )
        assertEquals(true, latchedAtSwap.get())
        assertEquals(listOf("core", "journal"), swaps.toList())
        assertEquals(CoreStoreLatch.State.Replaced(CoreStoreLatch.Outcome.REPAIRED), process.state.value)
    }

    // ---- The write routes ----

    @Test
    fun theReadsAllowedWhileLatchedAreExactlyTheSharedListOfPureReads() {
        // The same fixture the Swift test holds against `CoreCall.pureReadOps` (CoreDataIntegrityTests).
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val path = "Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/reads-while-store-latched.txt"
        while (dir.parentFile != null && !File(dir, path).isFile) dir = dir.parentFile
        val shared = File(dir, path).readLines().map(String::trim).filter(String::isNotEmpty).toSet()
        assertTrue(shared.isNotEmpty())
        assertEquals(shared, CoreRuntime.readsWhileLatched)
        process.replacing()
        for (op in shared) assertFalse(op, CoreRuntime.refusedByStoreLatch(op))
        // A name that only looks like a read is refused: the list is exact, not a prefix.
        for (op in listOf("read.dailyRows", "read.newWriter", "goose.newWriter", "biohack.takeDue", "analysis.background")) {
            assertTrue(op, CoreRuntime.refusedByStoreLatch(op))
        }
    }

    @Test
    fun whileLatchedOnlyReadsReachTheCore() {
        assertFalse(CoreRuntime.refusedByStoreLatch("sql.exec"))
        process.replacing()
        for (write in listOf("storePort.upsertMetricSeries", "storePort.hideDismissedSleepFromManagement", "storePort.dismissDetected",
            "sql.query", "sql.exec", "sql.execBatch", "write.ingestBatch", "food.logEntry", "input.write", "capture.quickLog",
            "sleep.writeSessions", "restMode.sync", "activity.answer", "some.newOp")) {
            assertTrue(write, CoreRuntime.refusedByStoreLatch(write))
        }
        for (read in listOf("read.sleepEpochs", "goose.todayCore", "biohack.stackRecipes", "storePort.journal",
            "storeFile.verify", "storeFile.foodRows", "analysis.passLog")) {
            assertFalse(read, CoreRuntime.refusedByStoreLatch(read))
        }
        // Refused before JNI: there is no native core here, so reaching it would throw.
        assertNull(CoreRuntime.call("storePort.upsertMetricSeries", "{}"))
        assertNull(CoreRuntime.call("sql.exec", "{}"))
        assertNull(CoreRuntime.call("write.ingestBatch", "{}"))
        assertNull(CoreRuntime.restModeCall("restMode.sync", JSONObject()))
        assertEquals("failed:storeReplaced", CoreRuntime.exportBackup("/x", "/y", "1", "1", null))
        // Of the dose journal, null would read as an answer about its file, and a card came over a journal that opens (`data-18`).
        val refused = runCatching {
            com.noop.biohack.BiohackFileGate.journal.swiftSide {
                val before = CoreRuntime.biohackCallPermit
                CoreRuntime.biohackCallPermit = { true }
                try { CoreRuntime.call("biohack.ensureSchema", "{}") } finally { CoreRuntime.biohackCallPermit = before }
            }
        }.exceptionOrNull()
        assertTrue("$refused", refused is IllegalStateException && refused.message.orEmpty().contains("a restore has the stores"))
    }

    @Test
    fun threeModeBiohackAdmissionFailsClosedAcrossModes() {
        val prevBarrier = CoreRuntime.BiohackAdmission.startupBarrierOpen
        val prevGen = CoreRuntime.BiohackAdmission.generationVerifier
        val prevScoped = CoreRuntime.BiohackAdmission.scopedRestoreVerifier
        try {
            CoreRuntime.BiohackAdmission.startupBarrierOpen = { true }
            CoreRuntime.BiohackAdmission.generationVerifier = { it == 42L }
            CoreRuntime.BiohackAdmission.scopedRestoreVerifier = { tok, op -> tok == "valid-tok" && op == "op-1" }

            // ORDINARY_READ permits pure read at matching generation, refuses writes & stale generation.
            CoreRuntime.BiohackAdmission.validate(
                "biohack.doseRead",
                CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ, "r1", 42L),
            )
            assertTrue(runCatching {
                CoreRuntime.BiohackAdmission.validate(
                    "biohack.doseWrite",
                    CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ, "w1", 42L),
                )
            }.isFailure)
            assertTrue(runCatching {
                CoreRuntime.BiohackAdmission.validate(
                    "biohack.doseRead",
                    CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_READ, "r2", 99L),
                )
            }.isFailure)

            // ORDINARY_WRITE refuses restore-only backupSnapshot / vaultImport.
            assertTrue(runCatching {
                CoreRuntime.BiohackAdmission.validate(
                    "biohack.backupSnapshot",
                    CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE, "b1", 42L),
                )
            }.isFailure)
            assertTrue(runCatching {
                CoreRuntime.BiohackAdmission.validate(
                    "biohack.vaultImport",
                    CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.ORDINARY_WRITE, "v1", 42L),
                )
            }.isFailure)

            // SCOPED_RESTORE_EXCLUSIVE requires an authenticated active token and rejects forged tokens.
            CoreRuntime.BiohackAdmission.validate(
                "biohack.backupSnapshot",
                CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE, "op-1", 42L, "valid-tok"),
            )
            assertTrue(runCatching {
                CoreRuntime.BiohackAdmission.validate(
                    "biohack.backupSnapshot",
                    CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE, "op-1", 42L, "forged"),
                )
            }.isFailure)
            assertTrue(runCatching {
                CoreRuntime.BiohackAdmission.validate(
                    "biohack.backupSnapshot",
                    CoreRuntime.BiohackAdmission.Ticket("/db", CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE, "op-1", 42L, null),
                )
            }.isFailure)
        } finally {
            CoreRuntime.BiohackAdmission.startupBarrierOpen = prevBarrier
            CoreRuntime.BiohackAdmission.generationVerifier = prevGen
            CoreRuntime.BiohackAdmission.scopedRestoreVerifier = prevScoped
        }
    }

    @Test
    fun quarantinedRestorePhaseIsDistinctFromRolledBackAndUndoMapsEveryStatus() {
        assertTrue(DoseArchive.RestoreCommitPhase.QUARANTINED != DoseArchive.RestoreCommitPhase.ROLLED_BACK)
        val statuses = com.noop.biohack.StackUndoStatus.entries
        assertEquals(7, statuses.size)
        val mapped = statuses.map { s ->
            com.noop.ui.biohack.IntakeCommitExecutor.mapStackUndoOutcome(
                com.noop.biohack.StackUndoOutcome(status = s, removedCount = if (s == com.noop.biohack.StackUndoStatus.UNDONE) 2 else 0, removedDoseIds = emptyList()),
            )
        }
        assertTrue(mapped[0] is com.noop.ui.biohack.IntakeUndoResult.Undone)
        assertEquals(com.noop.ui.biohack.IntakeUndoResult.WindowExpired, mapped[1])
        assertEquals(com.noop.ui.biohack.IntakeUndoResult.AlreadyUndone, mapped[2])
        assertTrue(mapped[3] is com.noop.ui.biohack.IntakeUndoResult.Failed)
        assertTrue(mapped[4] is com.noop.ui.biohack.IntakeUndoResult.Failed)
        assertTrue(mapped[5] is com.noop.ui.biohack.IntakeUndoResult.Failed)
        assertTrue(mapped[6] is com.noop.ui.biohack.IntakeUndoResult.Failed)
        assertEquals(-1, CoreRuntime.seedDemo())
        // The session open checks the latch with no `available` gate in front: its start must never run.
        process.replacing()
        assertFalse(CoreRuntime.openStoreOnce("strap", start = { org.junit.Assert.fail("the session started while latched"); true }))
    }

    @Test
    fun whileLatchedNoStrapFrameOrHistoryAttemptReachesTheCore() {
        CoreRuntime.resetScopeForTest(started = true, activeId = "strap")
        val receipt = StrapNativeSession.captureReceiptOwner { "strap" }
        var sent = 0
        val send: (ByteArray, Long) -> Boolean = { _, _ -> sent++; true }
        assertTrue(StrapNativeSession.offerLive(byteArrayOf(1), 0L, eligible = true, receipt = receipt, send = send).offeredToCore)
        assertEquals(1, sent)

        process.replacing()
        assertFalse("a live frame is dropped", StrapNativeSession.offerLive(byteArrayOf(1), 0L, true, receipt, send).offeredToCore)
        assertEquals(1, sent)
        // Each of these would reach JNI (and throw here) if the latch let it through.
        assertFalse(StrapNativeSession.liveFrame(byteArrayOf(1), 0L))
        assertFalse(StrapNativeSession.offloadBegin(false))
        StrapNativeSession.offloadFrame(byteArrayOf(1))
        val basis = StrapHistoryBasis(null, null, null, null, 1L)
        assertFalse("no sync begins", StrapNativeSession.syncBegin(8L, whoop5 = true, continued = false, offWrist = false))
        assertEquals(StrapFrameKind.REFUSED, StrapNativeSession.syncFrame(8L, 1L, byteArrayOf(1), basis))
        StrapNativeSession.flush()
        val off = AtomicReference<Boolean>()
        val answer = AtomicReference<StrapBlockAnswer>()
        Thread {
            off.set(CoreRuntime.awaitBanked(byteArrayOf(1), 10L))
            answer.set(StrapNativeSession.syncAnswer(8L, 1L, 10L))
        }.apply { start(); join(5_000) }
        assertEquals("nothing banked, so no acknowledgement", false, off.get())
        assertEquals("nothing may be told", StrapBlockAnswer.held(StrapBlockAnswer.STORE_LATCHED), answer.get())
    }

    @Test
    fun whileLatchedTheActiveStrapIsNotSentToTheCore() {
        CoreRuntime.resetScopeForTest(started = true, activeId = "strap")
        var sent = 0
        val invoker: (String) -> String? = { sent++; """{"ok":true}""" }
        assertTrue(CoreRuntime.applyDevicesUpdate("other", null, invoker = invoker))
        assertEquals(1, sent)
        process.replacing()
        // `shadow.devices` makes the core flush its collector into the store: refused like every other write.
        assertFalse(CoreRuntime.applyDevicesUpdate("third", listOf("third"), invoker = invoker))
        assertEquals(1, sent)
    }

    @Test
    fun theSessionOpensOwnDevicesUpdateIsRefusedOnceTheLatchClosed() {
        var sent = 0
        CoreRuntime.resetScopeForTest(started = false, invoker = { sent++; """{"ok":true}""" })
        val opened = AtomicReference<Boolean>()
        Thread {
            opened.set(
                CoreRuntime.openStoreOnce(
                    "strap",
                    start = {
                        // The active strap changes and the latch closes after openStoreOnce's own first check: the
                        // devices update its loop then sends must go through the latch.
                        StrapNativeSession.followActive("other")
                        process.replacing()
                        true
                    },
                    setFamily = {},
                    resetTally = {},
                ),
            )
        }.apply { start(); join(5_000) }
        assertEquals(false, opened.get())
        assertEquals("the devices update never reached the core", 0, sent)
    }

    @Test
    fun whileLatchedEveryAdmittedWriterIsRefused() = runBlocking {
        val latch = CoreStoreLatch()
        val admission = ProcessWriterAdmission(isRecoveryQuarantined = { latch.refusesWrites })
        assertTrue(admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { } is ProcessWriterAdmission.AdmissionResult.Executed)
        latch.replacing()
        for (kind in ProcessWriterAdmission.Kind.entries) {
            var ran = false
            val result = admission.admit(kind) { ran = true }
            assertTrue("$kind", result is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
            assertFalse(ran)
        }
    }

    @Test
    fun aNotificationActionWhileLatchedIsNotRunAndSaysWhyInTheSurfacesWords() {
        process.replacing()
        process.settle(CoreStoreLatch.Outcome.ROLLED_BACK)
        val intent = android.content.Intent(context, com.noop.notif.ActivitySuggestionActionReceiver::class.java)
            .setAction(com.noop.notif.ActivitySuggestionNotifier.ACTION_SAVE)
        // Latched, the receiver returns before goAsync: nothing is answered (no core call).
        com.noop.notif.ActivitySuggestionActionReceiver().onReceive(context, intent)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val notice = org.robolectric.Shadows.shadowOf(manager)
            .getNotification(com.noop.notif.ActivitySuggestionNotifier.RESTART_NOTICE_ID)
        checkNotNull(notice) { "the user was told" }
        assertEquals(GooseArchiveCopy.LATCHED_ROLLED_BACK_TITLE, notice.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals(GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY, notice.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
    }

    private fun restartNotice(): android.app.Notification? =
        org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
            .getNotification(com.noop.notif.ActivitySuggestionNotifier.RESTART_NOTICE_ID)

    @Test
    fun whileARestoreRunsTheNoticeSaysSoNotThatItDidNotFinish() {
        assertEquals(CoreStoreLatch.Begin.CLOSED, process.beginRestore())
        val intent = android.content.Intent(context, com.noop.notif.ActivitySuggestionActionReceiver::class.java)
            .setAction(com.noop.notif.ActivitySuggestionNotifier.ACTION_SAVE)
        com.noop.notif.ActivitySuggestionActionReceiver().onReceive(context, intent)
        val notice = checkNotNull(restartNotice())
        assertEquals(GooseArchiveCopy.RESTORING_NOTICE_TITLE, notice.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals(GooseArchiveCopy.RESTORING_NOTICE_BODY, notice.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun anActionTheLatchRefusedAfterTheTapPostsTheNoticeAndAnAcceptedOneDoesNot() = runBlocking {
        // The latch closes between the tap and the write: the write is refused, and the user is told.
        com.noop.notif.ActivitySuggestionNotifier.runAction(context) {
            process.beginRestore()
            com.noop.core.ActivitySuggestions.Outcome.Rejected
        }
        assertEquals(GooseArchiveCopy.RESTORING_NOTICE_TITLE, checkNotNull(restartNotice()).extras.getString(android.app.Notification.EXTRA_TITLE))
        com.noop.notif.ActivitySuggestionNotifier.cancelRestartNotice(context)
        process.resetForTest()
        // A write that went through before the latch closed needs no notice.
        com.noop.notif.ActivitySuggestionNotifier.runAction(context) {
            process.beginRestore()
            com.noop.core.ActivitySuggestions.Outcome.Saved
        }
        assertNull(restartNotice())
    }

    @Test
    fun aRestoreThatReopensTheLatchTakesItsNoticeAway() {
        database(CoreStoreFile.file(context))
        val archive = java.io.ByteArrayOutputStream().use { bytes ->
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("noop.sqlite"))
                zip.write("not a database".toByteArray())
                zip.closeEntry()
            }
            bytes.toByteArray()
        }
        CoreBackup.restore(
            context = context,
            input = java.io.ByteArrayInputStream(archive),
            allowOversize = true,
            // An action tapped while this restore runs posts the notice.
            captureRollback = { com.noop.notif.ActivitySuggestionNotifier.tellRestartRequired(it); DoseArchive.captureRollbackSnapshot(it) },
            replaceCore = { _, _, _ -> assertTrue(restartNotice() != null); "failed:damaged" },
        )
        assertEquals(CoreStoreLatch.State.Open, process.state.value)
        assertNull("the core refused before its swap: the notice is gone", restartNotice())
    }

    // ---- The surface ----

    @Test
    fun eachOutcomeHasItsOwnWordsAndOnlyARestartLeaves() {
        assertNull(coreStoreRestartCopy(CoreStoreLatch.State.Open))
        val working = checkNotNull(coreStoreRestartCopy(CoreStoreLatch.State.Restoring))
        assertFalse("no way out while the core restores", working.restart)
        assertEquals(GooseArchiveCopy.WORKING, working.body)
        fun body(outcome: CoreStoreLatch.Outcome?) = checkNotNull(coreStoreRestartCopy(CoreStoreLatch.State.Replaced(outcome)))
        assertEquals(GooseArchiveCopy.LATCHED_RESTORED_BODY, body(CoreStoreLatch.Outcome.RESTORED).body)
        assertEquals(GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY, body(CoreStoreLatch.Outcome.ROLLED_BACK).body)
        assertEquals(GooseArchiveCopy.LATCHED_REPAIRED_BODY, body(CoreStoreLatch.Outcome.REPAIRED).body)
        assertEquals(GooseArchiveCopy.LATCHED_UNFINISHED_BODY, body(null).body)
        val titles = listOf(CoreStoreLatch.Outcome.RESTORED, CoreStoreLatch.Outcome.ROLLED_BACK, CoreStoreLatch.Outcome.REPAIRED, null)
            .map { body(it) }
        assertTrue(titles.all { it.restart })
        assertEquals("four different messages", 4, titles.map { it.title + it.body }.toSet().size)
    }

    @Test
    fun theSurfaceCannotBeLeftAndItsOnlyButtonRestarts() {
        val latch = CoreStoreLatch()
        var restarts = 0
        var backsUnderneath = 0
        var dispatcher: OnBackPressedDispatcher? = null
        compose.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            GooseTheme {
                BackHandler { backsUnderneath++ } // a screen under the surface
                CoreStoreRestartSurface(latch = latch, restart = { restarts++ })
            }
        }
        compose.onNodeWithText(GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY).assertDoesNotExist()
        compose.runOnIdle {
            latch.replacing()
            latch.settle(CoreStoreLatch.Outcome.ROLLED_BACK)
        }
        compose.onNodeWithText(GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY).assertExists()
        compose.runOnIdle { requireNotNull(dispatcher).onBackPressed() }
        compose.onNodeWithText(GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY).assertExists()
        compose.runOnIdle { assertEquals("back never reaches the screen underneath", 0, backsUnderneath) }
        compose.onNodeWithText(GooseArchiveCopy.RESTART).performClick()
        compose.runOnIdle { assertEquals(1, restarts) }
        compose.onNodeWithText(GooseArchiveCopy.LATCHED_ROLLED_BACK_BODY).assertExists()
    }
}
