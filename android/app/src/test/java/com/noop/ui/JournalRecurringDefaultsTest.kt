package com.noop.ui

import com.noop.domain.JournalCatalog
import android.app.Application
import android.content.Context
import android.net.Uri
import com.noop.core.CoreBackup
import com.noop.core.CoreDeviceData
import com.noop.core.CoreImport
import com.noop.core.CoreRead
import com.noop.core.CoreRuntime
import com.noop.domain.JournalKind
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import com.noop.data.DataBackup
import com.noop.data.JournalAnswer
import com.noop.data.JournalCheckInDay
import com.noop.data.JournalCheckInState
import com.noop.data.JournalEntry
import com.noop.data.JournalRecurringDefaults
import com.noop.data.resolveJournalSpellings
import java.io.IOException
import com.noop.core.CoreUserInputs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.junit.Test

/** Synthetic native replies for the JVM. Restore tests also substitute store opening. */
@Implements(CoreRuntime::class, isInAndroidSdk = false)
class SyntheticJournalCore {
    @Implementation fun getAvailable() = true
    @Implementation fun openStore(storePath: String, deviceId: String, installResources: () -> Boolean) = true
    @Implementation fun call(op: String, args: String): String = when (op) {
        "import.file", "device.whoopMergeStep" -> {
            entered.countDown()
            """{"done":true}"""
        }
        // The restore reads the live core store only through the core (`CoreStoreFile`): this stand-in core answers
        // from the file the way the core's own SQLite would.
        "storeFile.snapshot" -> {
            val a = org.json.JSONObject(args)
            java.io.File(a.getString("path")).copyTo(java.io.File(a.getString("dest")))
            """{"ok":true}"""
        }
        "storeFile.verify" -> """{"ok":true,"integrity":"ok"}"""
        "storeFile.foodRows" -> """{"rows":[]}"""
        else -> error("Unexpected test RPC: $op")
    }

    @Implementation fun importBackup(source: String, scratch: String, allowOversize: Boolean): String {
        entered.countDown()
        check(releaseRestore.await(5, TimeUnit.SECONDS))
        return restoreResult
    }

    companion object {
        var entered = CountDownLatch(1)
        var restoreResult = "failed:synthetic"
        var releaseRestore = CountDownLatch(0)
    }
}

@Implements(CoreRead::class, isInAndroidSdk = false)
class SyntheticOpenCore {
    @Implementation fun open(context: Context) = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class JournalRecurringDefaultsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @org.junit.Before
    @org.junit.After
    fun resetSyntheticProcessRestoreState() {
        CoreUserInputs::class.java.getDeclaredField("restartRequired").apply {
            isAccessible = true
            setBoolean(null, false)
        }
        // A rollback with the scope marked started sets the process's store latch, which would refuse the next test's writes.
        com.noop.core.CoreStoreLatch.process.resetForTest()
    }


    private fun assertWaitsForApply(rpc: () -> Unit) = runBlocking {
        val start = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempting = CountDownLatch(1)
        SyntheticJournalCore.entered = CountDownLatch(1)
        CoreRuntime.resetScopeForTest(started = true)
        try {
            val apply = async(Dispatchers.IO) {
                val day = JournalCheckInDay("2040-01-01", {
                    start.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    emptyMap()
                }, { _, _, _ -> })
                day.update { applyDefaults(mapOf("Q" to true), mapOf("q" to true), listOf(JournalCatalogItem("Q"))) }
            }
            assertTrue(start.await(5, TimeUnit.SECONDS))
            val competitor = async(Dispatchers.IO) { attempting.countDown(); rpc() }
            try {
                assertTrue(attempting.await(5, TimeUnit.SECONDS))
                assertFalse("Native mutation entered during Apply", SyntheticJournalCore.entered.await(250, TimeUnit.MILLISECONDS))
            } finally {
                release.countDown()
            }
            assertFalse(apply.await().writeFailed)
            competitor.await()
            assertEquals(0L, SyntheticJournalCore.entered.count)
        } finally {
            release.countDown()
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test @Config(shadows = [SyntheticJournalCore::class])
    fun nativeImportWaitsForApply() = assertWaitsForApply {
        val file = File(context.cacheDir, "synthetic.csv").apply { writeText("day,answer") }
        val result = runBlocking { CoreImport.importFile(context, Uri.fromFile(file), CoreImport.Kind.WHOOP, "synthetic", "CSV") }
        assertNotNull(result)
    }

    @Test @Config(shadows = [SyntheticJournalCore::class])
    fun mergeChunkWaitsForApply() = assertWaitsForApply {
        assertTrue(CoreDeviceData.mergeStep(null, 1)!!.done)
    }

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun normalRestoreWaitsForApply() = assertWaitsForApply {
        SyntheticJournalCore.restoreResult = "tooLarge:synthetic"
        assertTrue(CoreBackup.import(context, byteArrayOf(1).inputStream()) is CoreBackup.Result.TooLarge)
    }

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun oversizedRestoreWaitsForApply() = assertWaitsForApply {
        val dir = File(context.cacheDir, "core-backup").apply { mkdirs() }
        File(dir, "import.noopbak").writeBytes(byteArrayOf(1))
        SyntheticJournalCore.restoreResult = "failed:synthetic"
        assertTrue(CoreBackup.importStagedAnyway(context) is CoreBackup.Result.Failed)
    }

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun restoredStoreRejectsFurtherJournalMutations() = assertRetiredStore("imported")

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun copyFailureAfterUnlinkRollsBack() = assertRetiredStore("failed:copyFailedKept")

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun failedVerificationAfterRollbackRestoresOldStore() = assertRetiredStore("failed:postRestoreRolledBack")

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun failedVerificationAfterRemovalRestoresOldStore() = assertRetiredStore("failed:postRestoreRemoved")

    private fun assertRetiredStore(reply: String) = runTest {
        SyntheticJournalCore.restoreResult = reply
        SyntheticJournalCore.entered = CountDownLatch(1)
        SyntheticJournalCore.releaseRestore = CountDownLatch(1)
        val committed = reply == "imported"
        val liveCore = com.noop.core.DoseArchive.coreFile(context)
        liveCore.parentFile?.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(liveCore, null).use {
            it.execSQL("CREATE TABLE IF NOT EXISTS journal_restore_probe(id INTEGER PRIMARY KEY)")
        }
        var writes = 0
        val store = CoreUserInputs(context) { _, _ -> writes++; """{"ok":true}""" }
        val entry = JournalEntry(JOURNAL_DEVICE_ID, "2040-01-01", "Q", false)
        val day = JournalCheckInDay(entry.day, { emptyMap() }, { _, _, _ -> writes++ })
        try {
            com.noop.biohack.FakeCoreBiohackSeam.install()
            val restore = async(Dispatchers.IO) { CoreBackup.import(context, byteArrayOf(1).inputStream()) }
            assertTrue(SyntheticJournalCore.entered.await(5, TimeUnit.SECONDS))
            val queuedWrite = async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    store.writeJournal(listOf(entry))
                    false
                } catch (_: CoreUserInputs.RestartRequired) {
                    true
                }
            }
            assertFalse(queuedWrite.isCompleted)
            SyntheticJournalCore.releaseRestore.countDown()
            val result = restore.await()
            val rejected = queuedWrite.await()
            assertEquals("Transport writes after $reply", if (committed) 0 else 1, writes)
            assertEquals(committed, rejected)
            if (committed) {
                assertEquals(CoreBackup.Result.Imported, result)
            } else {
                val message = (result as CoreBackup.Result.Failed).why
                assertTrue(message.contains(reply.substringAfter(':')))
                assertTrue(message.contains("Both stores were rolled back"))
                // The rollback replaced the core's store under its open session: a restart is owed, as after a restore.
                assertTrue(message.contains("Restart Goose"))
                android.database.sqlite.SQLiteDatabase.openDatabase(liveCore.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT count(*) FROM journal_restore_probe", null).use { assertTrue(it.moveToFirst()) }
                }
                store.writeJournal(listOf(entry))
                assertEquals(2, writes)
                return@runTest
            }
            for (mutation: suspend () -> Unit in listOf<suspend () -> Unit>(
                { CoreUserInputs.withJournalWriteLock { writes++ } },
                { store.writeJournal(listOf(entry)) },
                { store.deleteJournal(entry.deviceId, entry.day, entry.question) },
                { store.replaceJournal(entry.deviceId, entry.day, entry.day, listOf(entry)) },
                { day.update { applyDefaults(mapOf("Q" to true), mapOf("q" to true), listOf(JournalCatalogItem("Q"))) } },
            )) {
                try {
                    mutation()
                    fail("Journal accepted a mutation after restore")
                } catch (_: CoreUserInputs.RestartRequired) {
                    assertEquals(0, writes)
                }
            }
        } finally {
            com.noop.biohack.FakeCoreBiohackSeam.uninstall()
            SyntheticJournalCore.releaseRestore.countDown()
        }
    }

    @Test @Config(shadows = [SyntheticJournalCore::class, SyntheticOpenCore::class])
    fun preReplacementFailuresAndOversizeKeepStoreWritable() = runTest {
        var writes = 0
        val store = CoreUserInputs(context) { _, _ -> writes++; """{"ok":true}""" }
        val entry = JournalEntry(JOURNAL_DEVICE_ID, "2040-01-01", "Q", false)
        val replies = listOf("failed:archiveUnreadable", "failed:noDatabaseEntry", "failed:notSQLite",
            "failed:foreignBackup", "failed:damaged", "failed:importFailed", "tooLarge:synthetic")
        replies.forEachIndexed { index, reply ->
            SyntheticJournalCore.restoreResult = reply
            val result = CoreBackup.import(context, byteArrayOf(1).inputStream())
            if (reply.startsWith("tooLarge:")) {
                assertEquals(CoreBackup.parse(reply), result)
            } else {
                val failure = result as CoreBackup.Result.Failed
                assertTrue(failure.why.contains(reply.substringAfter(':')))
                // The core refused before touching its store: nothing is rolled back, and no restart is owed.
                assertTrue(failure.why.contains("Your current data is untouched"))
                assertFalse(failure.why.contains("rolled back"))
                assertFalse(failure.why.contains("Restart"))
            }
            store.writeJournal(listOf(entry))
            assertEquals(index + 1, writes)
        }
    }

    private fun starterCatalog(fields: String = """"hidden":false"""): String {
        val starter = JournalCatalog.starterQuestions.first()
        return """[{"canonical":"$starter","kind":"bool",$fields,"custom":false}]"""
    }

    @Test fun duplicateVisibilityPermitsNoApply() {
        val conflicts = listOf(
            """"hidden":true,"hidden":false""", """"hidden":true,"hid\u0064en":false""",
            """"hidden":false,"canonical":"other"""", """"hidden":false,"kind":"numeric"""",
            """"hidden":false,"extra":{"key":1,"key":2}""",
        )
        val row = starterCatalog().removeSurrounding("[", "]")
        val sameKey = row.replace(JournalCatalog.starterQuestions.first(), "  ${JournalCatalog.starterQuestions.first().uppercase()} ")
        assertInvalidCatalogs(conflicts.map(::starterCatalog) + "[$row,$sameKey]")
    }

    @Test fun malformedStringsCannotAuthorizeDefaults() {
        val invalidStrings = ('\u0000'..'\u001f').map(Char::toString) + listOf(
            """\v""", """\x20""", """\u12""", """\u123z""", """\uD800""", """\uDC00""",
            """\uD800\u0041""", """\uDC00\uD800""", "\ud800", "\udc00",
        )
        assertInvalidCatalogs(listOf(starterCatalog(""""hid\den":false""")) +
            invalidStrings.map { starterCatalog(""""hidden":false,"displayName":"$it"""") })
    }

    @Test fun malformedGrammarCannotAuthorizeDefaults() {
        val invalidNumbers = listOf("01", "-01", "-", "+1", ".5", "1.", "1e", "1e+", "1E-", "NaN", "Infinity", "١")
        val valid = starterCatalog()
        val deep = "[".repeat(256) + "null" + "]".repeat(256)
        assertInvalidCatalogs(invalidNumbers.map { starterCatalog(""""hidden":false,"metadata":[{"n":$it}]""") } +
            listOf(valid.replace("}]", ",}]"), valid.replace("}]", "},]"), valid + " 0", valid + "\u00a0",
                starterCatalog("hidden:false"), starterCatalog("'hidden':false"), starterCatalog(""""hidden":False"""),
                starterCatalog(""""hidden":/**/false"""), starterCatalog(""""hidden":false,"deep":$deep""")))
    }

    @Test fun validEscapesNumbersAndMetadataLoad() {
        val prefs = context.getSharedPreferences("noop_prefs", 0)
        val json = """[{"canonical":"Q","kind":"bool","hid\u0064en":false,"custom":true,
            "displayName":"\u0041\uD83D\uDE03😀\"\\\/\b\f\n\r\t","sortIndex":1.2e1,
            "meta":{"🌱":[-0,0.125e-9,1E+400,true,false,null,{}]}}]"""
        prefs.edit().putString("noop.journalCatalogV2", json).commit()
        val item = loadStrictJournalCatalogItems(context).single()
        assertEquals("A😃😀\"\\/\b\u000c\n\r\t", item.displayName)
        assertEquals(12, item.sortIndex)
    }

    private fun assertInvalidCatalogs(fixtures: List<String>) = runTest {
        val starter = JournalCatalog.starterQuestions.first()
        val defaults = JournalRecurringDefaults.set(context, starter, true)
        val prefs = context.getSharedPreferences("noop_prefs", 0)
        var writes = 0
        val day = JournalCheckInDay("2040-01-01", { emptyMap() }, { _, _, _ -> writes++ })
        suspend fun load(apply: Boolean) = JournalCheckInState.load {
            fun catalog() = JournalCatalog.resolve(emptyList(), loadStrictJournalCatalogItems(context))
            val snapshot = day.update {
                if (apply) applyDefaults(mapOf(starter to true), defaults, catalog())
            }
            JournalCheckInState.Ready(snapshot, catalog())
        }
        prefs.edit().putString("noop.journalCatalogV2", starterCatalog()).commit()
        assertTrue(load(false) is JournalCheckInState.Ready)
        val accepted = mutableListOf<Int>()
        val error = JournalCheckInState.Failed("Saved journal catalog is unreadable.")
        for ((index, json) in fixtures.withIndex()) {
            prefs.edit().putString("noop.journalCatalogV2", json).commit()
            val initial = load(false)
            val submitted = load(true)
            if (initial != error || submitted != error) accepted.add(index)
        }
        assertEquals("Accepted invalid fixtures $accepted", 0, writes)
        assertTrue("Expected the catalog error for fixtures $accepted", accepted.isEmpty())
    }

    @Test fun snapshotWaitsForNativeDevicePublication() {
        CoreRuntime.resetScopeForTest(started = true, activeId = "a")
        val original = CoreRuntime.readerScopeSnapshot()
        val mutated = CountDownLatch(1)
        val publish = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val update = pool.submit<Boolean> {
                CoreRuntime.applyDevicesUpdate("b", emptyList()) {
                    mutated.countDown()
                    check(publish.await(5, TimeUnit.SECONDS))
                    """{"ok":true}"""
                }
            }
            assertTrue(mutated.await(5, TimeUnit.SECONDS))
            val snapshot = pool.submit<String> {
                reading.countDown()
                CoreRuntime.readerScopeSnapshot().scope.activeDeviceId
            }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { snapshot.get(250, TimeUnit.MILLISECONDS) }
            publish.countDown()
            assertTrue(update.get(5, TimeUnit.SECONDS))
            assertEquals("b", snapshot.get(5, TimeUnit.SECONDS))
            CoreRuntime.applyDevicesUpdate("a", emptyList()) { """{"ok":true}""" }
            val returned = CoreRuntime.readerScopeSnapshot()
            assertEquals(original.scope, returned.scope)
            assertTrue(returned.generation > original.generation)
            assertTrue(returned.revision > original.revision)
        } finally {
            publish.countDown()
            pool.shutdown()
            pool.awaitTermination(5, TimeUnit.SECONDS)
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test fun damagedPreferenceValuesAreRepairable() {
        val context: Context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("noop_prefs", 0)
        val key = "noop.journalRecurringDefaults.v1"
        prefs.edit().putString(key, "{broken").commit()
        assertTrue(JournalRecurringDefaults.load(context).isEmpty())
        JournalRecurringDefaults.set(context, "Broken", null)
        assertEquals("{}", prefs.getString(key, null))
        prefs.edit().putInt(key, 4).commit()
        assertTrue(JournalRecurringDefaults.load(context).isEmpty())
        JournalRecurringDefaults.set(context, "Fresh", false)
        assertEquals(mapOf("fresh" to false), JournalRecurringDefaults.load(context))
        prefs.edit().putString(key, """{"valid":true,"empty":null,"number":1,"quoted":"false"}""").commit()
        assertEquals(mapOf("valid" to true), JournalRecurringDefaults.load(context))
        JournalRecurringDefaults.set(context, "New", false)
        assertEquals(mapOf("valid" to true, "new" to false), JournalRecurringDefaults.load(context))
        assertFalse(prefs.getString(key, "")!!.contains("quoted"))
    }

    @Test fun numericOrRemovedQuestionsCannotReceiveBooleanWrites() = runTest {
        val writes = mutableListOf<String>()
        val day = JournalCheckInDay("2040-01-01", { emptyMap() }, { _, q, _ -> writes += q })
        val catalog = listOf(JournalCatalogItem("Amount", kind = JournalKind.Numeric("min")))
        val configured = mapOf("amount" to true, "retired" to false)
        assertTrue(JournalRecurringDefaults.pending(configured, catalog, emptySet()).isEmpty())
        val result = day.update {
            applyDefaults(mapOf("Amount" to true, "Retired" to false), configured, catalog)
            for (value in listOf(true, false, null)) setBooleanAnswer("Amount", value, catalog)
        }
        assertFalse(result.writeFailed)
        assertTrue(writes.isEmpty())
    }

    @Test fun competingAnswerWinsBetweenMergedReadAndNativeInsert() = runTest {
        val question = "Duration"
        val catalog = listOf(JournalCatalogItem(question, kind = JournalKind.Bool))
        for (competing in listOf(JournalAnswer(false), JournalAnswer(true, 3.5))) {
            val rows = mutableMapOf<String, JournalAnswer>()
            val scoped = JournalCheckInDay("2040-01-01", { rows.toMap() },
                { _, _, _ -> error("unconditional write") },
                { _, item, value ->
                    rows[item.canonical] = competing
                    rows.putIfAbsent(item.canonical, JournalAnswer(value))
                })
            val updated = scoped.update { applyDefaults(mapOf(question to true), mapOf("duration" to true), catalog) }
            assertFalse(updated.writeFailed)
            assertEquals(competing, updated.answers[question])
        }
    }

    @Test fun recordedNumberSurvivesBooleanCatalogConversion() = runTest {
        val item = JournalCatalogItem("Duration", kind = JournalKind.Bool)
        val original = mapOf("DURATION" to JournalAnswer(true, 32.5))
        var writes = 0
        val day = JournalCheckInDay("2040-01-01", { original }, { _, _, _ -> writes++ })
        val result = day.update {
            for (value in listOf(true, false, null)) setBooleanAnswer(item.canonical, value, listOf(item))
            applyDefaults(mapOf("Duration" to true), mapOf("duration" to true), listOf(item))
        }
        assertFalse(result.writeFailed)
        assertEquals(0, writes)
        assertEquals(original, result.answers)
    }

    @Test fun missingCatalogUsesStartersButCorruptCatalogNeverConfirmsADefault() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("noop_prefs", 0)
        val key = "noop.journalCatalogV2"
        val starter = JournalCatalog.starterQuestions.first()
        fun catalog() = JournalCatalog.resolve(emptyList(), loadStrictJournalCatalogItems(context))
        assertTrue(catalog().any { it.canonical == starter })
        val defaults = JournalRecurringDefaults.set(context, starter, true)
        var writes = 0
        val day = JournalCheckInDay("2040-01-01", { emptyMap() }, { _, _, _ -> writes++ })
        val pending = JournalRecurringDefaults.pending(defaults, catalog(), emptySet())
        assertEquals(mapOf(starter to true), pending)
        for (bad in listOf("{broken", "[] trailing", " ", "[null]", """[{"canonical":"bad","kind":"number"}]""")) {
            prefs.edit().putString(key, bad).commit()
            assertThrows(CorruptJournalCatalog::class.java) { catalog() }
            try {
                day.update { applyDefaults(pending, defaults, catalog()) }
                fail("Apply accepted a corrupt catalog")
            } catch (_: CorruptJournalCatalog) {
                assertEquals(0, writes)
            }
            assertEquals(bad, prefs.getString(key, null))
        }
        prefs.edit().putInt(key, 9).commit()
        assertThrows(CorruptJournalCatalog::class.java) { catalog() }
        saveJournalCatalogItems(context, listOf(JournalCatalogItem(starter, hidden = true)))
        assertFalse(catalog().any { it.canonical == starter })
    }

    @Test fun unavailableSourceAbortsBeforeWriting() = runTest {
        for (failedId in listOf(JOURNAL_DEVICE_ID, "my-whoop")) {
            var fail = true
            var writes = 0
            val day = JournalCheckInDay("2040-01-01", { d ->
                JournalIsolation.readMerged("my-whoop", d, d) { id, _, _ ->
                    if (id == failedId && fail) {
                        fail = false
                        throw IOException("Synthetic source unavailable")
                    }
                    emptyList<JournalEntry>()
                }.associate { it.question to JournalAnswer(it.answeredYes, it.numericValue) }
            }, { _, _, _ -> writes++ })
            val result = day.update { applyDefaults(mapOf("Q" to true), mapOf("q" to true), listOf(JournalCatalogItem("Q"))) }
            assertEquals(0, writes)
            assertTrue(result.writeFailed)
            assertTrue(result.answers.isEmpty())
        }
    }

    @Test fun catalogAliasAtConditionalInsertPreservesImportedNumericWinner() = runTest {
        val dayKey = "2040-01-01"
        val item = JournalCatalogItem("Duration logged", aliases = listOf("Synthetic duration"))
        saveJournalCatalogItems(context, listOf(item))
        val catalog = JournalCatalog.resolve(listOf("Synthetic duration"), loadStrictJournalCatalogItems(context), starter = emptyList())
        assertEquals(listOf(item), catalog)
        val imported = JournalEntry("my-whoop", dayKey, "Synthetic duration", true, numericValue = 3.5)
        var importVisible = false
        var inserts = 0
        val store = CoreUserInputs(context) { op, raw ->
            assertEquals("journal.insertIfAbsent", op)
            val wire = JSONObject(raw)
            assertEquals(JOURNAL_DEVICE_ID, wire.getString("source"))
            assertEquals("fixture", wire.getString("expectedOwner"))
            assertEquals(dayKey, wire.getString("day"))
            assertEquals(item.canonical, wire.getString("question"))
            assertFalse(wire.getBoolean("answeredYes"))
            val identity = org.json.JSONArray(wire.getString("journalCatalog")).getJSONObject(0)
            assertEquals(item.canonical, identity.getString("canonical"))
            assertEquals(imported.question, identity.getJSONArray("aliases").getString(0))
            inserts++
            importVisible = true
            """{"inserted":false}"""
        }
        val day = JournalCheckInDay(dayKey, {
            val rows = if (importVisible) listOf(imported) else emptyList()
            resolveJournalSpellings(rows, catalog).associate { it.question to JournalAnswer(it.answeredYes, it.numericValue) }
        }, { _, _, _ -> error("Explicit write would clobber the import") },
            { d, question, answer -> store.insertDefaultIfAbsent(JOURNAL_DEVICE_ID, d, question, answer, expectedOwner = "fixture") })
        val defaults = mapOf("duration logged" to false)
        repeat(2) {
            val result = day.update { applyDefaults(mapOf(item.canonical to false), defaults, catalog) }
            assertFalse(result.writeFailed)
            assertEquals(3.5, result.answers.getValue(imported.question).numericValue!!, 0.0)
            assertTrue(JournalRecurringDefaults.pending(defaults, catalog, result.answers.keys).isEmpty())
        }
        assertEquals(1, inserts)
    }

    @Test fun explicitWriterCannotInterleaveWithAbsenceCheckAndInsert() = runTest {
        val checked = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val history = mutableMapOf<String, Boolean>()
        val order = mutableListOf<String>()
        val key = "2040-01-01"
        val store = CoreUserInputs(RuntimeEnvironment.getApplication()) { op, args ->
            assertEquals("input.journalWrite", op)
            val row = JSONObject(args).getJSONArray("rows").getJSONObject(0)
            val value = row.getBoolean("answeredYes")
            order += if (value) "default" else "explicit"
            history[row.getString("question")] = value
            """{"ok":true}"""
        }
        val day = JournalCheckInDay(key, {
            val snapshot = history.mapValues { JournalAnswer(it.value) }
            checked.complete(Unit)
            releaseRead.await()
            snapshot
        }, { date, q, v -> write(store, listOf(JournalEntry(JOURNAL_DEVICE_ID, date, q, v!!))) })
        val apply = async { day.update {
            applyDefaults(mapOf("Q" to true), mapOf("q" to true), listOf(JournalCatalogItem("Q")))
        } }
        checked.await()
        val explicit = async(Dispatchers.IO) {
            // Already on the transport dispatcher, so only the journal lock can suspend this write.
            val writing = async(start = CoroutineStart.UNDISPATCHED) {
                store.writeJournal(listOf(JournalEntry(JOURNAL_DEVICE_ID, key, "Q", false)))
            }
            try {
                assertFalse(writing.isCompleted)
            } finally {
                releaseRead.complete(Unit)
            }
            writing.await()
        }
        assertFalse(apply.await().writeFailed)
        explicit.await()
        assertEquals(listOf("default", "explicit"), order)
        assertEquals(false, history["Q"])
    }

    @Test fun configuringAndClearingNeverWritesHistory() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = JournalRecurringDefaults
        val history = mutableMapOf<Pair<String, String>, Boolean>()
        val day = JournalCheckInDay("2040-01-02", { emptyMap() }, { d, q, value -> history[d to q] = value!! })
        val catalog = listOf(JournalCatalogItem("Custom"))
        assertTrue(store.pending(store.load(context), catalog, day.answers().keys).isEmpty())
        store.set(context, "  CUSTOM", false)
        assertEquals(mapOf("custom" to false), store.load(context))
        assertTrue(context.getSharedPreferences("noop_prefs", 0).contains("noop.journalRecurringDefaults.v1"))
        assertEquals(mapOf("Custom" to false), store.pending(store.load(context), catalog, day.answers().keys))
        store.set(context, "Custom", null)
        assertTrue(store.load(context).isEmpty())
        assertTrue(history.isEmpty())
    }

    @Test fun confirmedBatchPinsDayAndRefreshesAfterPartialFailure() = runTest {
        val selected = "2040-01-01"
        val native = mutableMapOf<Pair<String, String>, Boolean>()
        val imported = mutableMapOf("Existing" to false)
        val defaults = listOf("existing", "first", "arrives", "fails", "later").associateWith { true }
        val items = listOf("Existing", "First", "Arrives", "Fails", "Later").map { JournalCatalogItem(it) }
        val reads = mutableListOf<String>()
        var displayed = selected
        val day = JournalCheckInDay(displayed, { d ->
            reads.add(d)
            (imported + native.filterKeys { it.first == d }.mapKeys { it.key.second }).mapValues { JournalAnswer(it.value) }
        }, { d, q, value ->
            check(q != "Fails")
            native[d to q] = value!!
            imported["Arrives"] = false
        })
        val requested = JournalRecurringDefaults.pending(defaults, items, day.answers().keys)
        displayed = "2040-01-02"
        val result = day.update { applyDefaults(requested, defaults, items) }
        assertTrue(result.writeFailed)
        assertEquals(mapOf((selected to "First") to true), native)
        assertEquals(mapOf("Existing" to false, "First" to true, "Arrives" to false), result.answers.mapValues { it.value.yes })
        assertTrue(reads.all { it == selected })
        assertFalse(reads.contains(displayed))
        assertEquals(setOf("Fails", "Later"), JournalRecurringDefaults.pending(defaults, items, result.answers.keys).keys)
    }

    @Test fun skipRemovesOnlyNativeOverrideAndRefreshesImport() = runTest {
        val imported = mapOf("Question" to false)
        val native = mutableMapOf("Question" to true)
        val day = JournalCheckInDay("2040-01-02", { (imported + native).mapValues { JournalAnswer(it.value) } }, { _, q, value ->
            if (value == null) native.remove(q) else native[q] = value
        })
        val result = day.update { setBooleanAnswer("Question", null, listOf(JournalCatalogItem("Question"))) }
        assertFalse(result.writeFailed)
        assertTrue(native.isEmpty())
        assertEquals(imported, result.answers.mapValues { it.value.yes })
    }

    @Test fun resolvesOnlyUnansweredVisibleCanonicalQuestions() {
        val visible = listOf(JournalCatalogItem("Imported Name"), JournalCatalogItem("Native"),
            JournalCatalogItem("Custom", displayName = "Renamed"), JournalCatalogItem("Hidden", hidden = true))
        val defaults = mapOf("imported name" to true, "native" to false, "custom" to false,
            "hidden" to true, "deleted" to false)
        val pending = JournalRecurringDefaults.pending(defaults, visible, listOf("Imported\u00a0 Name ", "NATIVE"))
        assertEquals(mapOf("Custom" to false), pending)
    }

    /** DC-P3FBW-548 & DC-P3FBW-549 (DC-OWN-1359..1365): missing vs malformed catalogue + imported numeric winner under conditional insert. */
    @Test fun missingVsMalformedCatalogueGatesDefaultWritesAndPreservesImportedNumericWinner() = runTest {
        val prefs = context.getSharedPreferences("noop_prefs", 0)
        val starter = JournalCatalog.starterQuestions.first()
        prefs.edit().remove("noop.journalCatalogV2").commit()
        val configuredDefaults = JournalRecurringDefaults.set(context, starter, true)

        // 1. Missing catalogue falls back cleanly to starterQuestions and applies only unanswered bool defaults.
        val writtenWhenMissing = mutableListOf<String>()
        val missingDay = JournalCheckInDay(
            day = "2040-02-01",
            read = { emptyMap() },
            write = { _, q, _ -> writtenWhenMissing += q },
        )
        val missingLoaded = JournalCheckInState.load {
            val cat = JournalCatalog.resolve(emptyList(), loadStrictJournalCatalogItems(context))
            val snap = missingDay.update { applyDefaults(mapOf(starter to true), configuredDefaults, cat) }
            JournalCheckInState.Ready(snap, cat)
        }
        assertTrue(missingLoaded is JournalCheckInState.Ready)
        assertEquals(listOf(starter), writtenWhenMissing)

        // 2. Malformed catalogue fails closed and prohibits 100% of default writes (0 writes).
        var malformedWrites = 0
        val malformedDay = JournalCheckInDay(
            day = "2040-02-02",
            read = { emptyMap() },
            write = { _, _, _ -> malformedWrites++ },
        )
        for (corruptJson in listOf("[{corrupt", "null", """[{"canonical":"$starter","kind":"unknown"}]""")) {
            prefs.edit().putString("noop.journalCatalogV2", corruptJson).commit()
            val failedLoad = JournalCheckInState.load {
                val cat = JournalCatalog.resolve(emptyList(), loadStrictJournalCatalogItems(context))
                val snap = malformedDay.update { applyDefaults(mapOf(starter to true), configuredDefaults, cat) }
                JournalCheckInState.Ready(snap, cat)
            }
            assertEquals(JournalCheckInState.Failed("Saved journal catalog is unreadable."), failedLoad)
        }
        assertEquals(0, malformedWrites)

        // 3. Conditional insert against an imported numeric winner preserves the numeric value without overwrite.
        val numericAliasItem = JournalCatalogItem("Magnesium intake", aliases = listOf("Imported Mag mg"))
        saveJournalCatalogItems(context, listOf(numericAliasItem))
        val resolvedCatalog = JournalCatalog.resolve(listOf("Imported Mag mg"), loadStrictJournalCatalogItems(context), starter = emptyList())
        val importedNumeric = JournalEntry("my-whoop", "2040-02-03", "Imported Mag mg", true, numericValue = 400.0)
        var unconditionalWrites = 0
        val numericWinnerDay = JournalCheckInDay(
            day = "2040-02-03",
            read = {
                resolveJournalSpellings(listOf(importedNumeric), resolvedCatalog)
                    .associate { it.question to JournalAnswer(it.answeredYes, it.numericValue) }
            },
            write = { _, _, _ -> unconditionalWrites++ },
        )
        val winnerSnap = numericWinnerDay.update {
            applyDefaults(mapOf("Magnesium intake" to false), mapOf("magnesium intake" to false), resolvedCatalog)
        }
        assertFalse(winnerSnap.writeFailed)
        assertEquals(0, unconditionalWrites)
        assertEquals(400.0, winnerSnap.answers.getValue("Imported Mag mg").numericValue!!, 0.0)
    }
}
