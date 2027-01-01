package com.noop.core

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import com.noop.ui.sleep.GooseSleepActions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import com.noop.data.SleepSession
import com.noop.ui.sleep.loadNightActions
import com.noop.ui.sleep.NightActions
import com.noop.ui.sleep.SleepControl
import com.noop.ui.sleep.controls
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], manifest = org.robolectric.annotation.Config.NONE,
    application = android.app.Application::class)
class SleepActionsTest {
    private val date = LocalDate.parse("2025-01-02")
    private val scope = SleepActions.Scope("sample:strap-noop", date)
    private val end = Instant.parse("2025-01-01T20:00:00Z").epochSecond
    private val block = SleepActions.Block(scope, end - 2000, end - 1800, end)

    @Test fun partialEpochSetSuppressesBothImportedAndMixedSourceWakeActions() = runBlocking {
        val zone = ZoneId.of("UTC")
        val start = date.atStartOfDay(zone).toEpochSecond()
        val early = SleepSession("strap", start - 3600, start + 7 * 3600, null, null, null, null)
        val late = early.copy(startTs = start + 12 * 3600, endTs = start + 13 * 3600)
        val nap = late.copy(deviceId = "strap-noop", userEdited = true, stagesJSON = """{"asleep":60}""")
        var lookups = 0
        val actions = SleepActions(readerIntegrated = true, call = { _, _ ->
            lookups++
            """{"wakeConfirm":null,"splitMerge":null}"""
        })
        val first = early.startTs to early.endTs
        val second = late.startTs to late.endTs
        suspend fun load(imported: List<SleepSession>, computed: List<SleepSession>, spans: List<Pair<Long, Long>>) =
            loadNightActions(date, zone, spans, CoreRead.WakeTarget("strap:${early.startTs}", early.endTs), actions) { isComputed, _, _ -> if (isComputed) computed else imported }
        val partial = listOf(load(listOf(early, late), emptyList(), listOf(first)), load(listOf(early), listOf(nap), listOf(first)))
        assertTrue("Partial sets must be suppressed", partial.all { it.isEmpty() })
        assertEquals(0, lookups)

        val staged = nap.copy(stagesJSON = """{"asleep":60,"light":1}""")
        val minutesOnly = nap.copy(stagesJSON = """[{"stage":"asleep","min":60}]""")
        val segmented = nap.copy(stagesJSON = """[{"start":0,"end":3600,"stage":"asleep"}]""")
        for (ignored in listOf(staged, minutesOnly, nap.copy(userEdited = false))) {
            assertEquals(early.startTs, load(listOf(early), listOf(ignored), listOf(first)).single().blocks.single().start)
            assertTrue(load(listOf(early), listOf(ignored), listOf(first, second)).isEmpty())
        }
        for (row in listOf(late, nap, segmented)) {
            val groups = if (row == late) load(listOf(early, row), emptyList(), listOf(first, second))
                else load(listOf(early), listOf(row), listOf(first, second))
            val wake = groups.single { it.containsWakeCandidate }.wakeTarget!!
            assertEquals("strap:${early.startTs}", wake.id)
        }
        assertTrue(load(listOf(early, late), emptyList(), listOf(first, first)).isEmpty())
        assertTrue(load(listOf(early, late), listOf(nap), listOf(first, second, second)).isEmpty())
        assertTrue(load(listOf(early.copy(deviceId = "")), emptyList(), listOf(first)).isEmpty())
        assertEquals(staged.startTs, load(emptyList(), listOf(staged), listOf(second)).single().blocks.single().start)

    }

    @Test fun allFiveCallsUseTheStoredOwnerAndDetectedOnsetAndRefreshOnlyWrites() = runBlocking {
        val row = SleepSession(deviceId = scope.owner, startTs = block.detectedStart, endTs = end,
            startTsAdjusted = block.start, efficiency = null, restingHr = null, avgHrv = null, stagesJSON = null)
        assertEquals(block, SleepActions.Block.from(row, ZoneId.of("Asia/Singapore")))
        val calls = mutableListOf<String>()
        val refreshed = mutableListOf<LocalDate>()
        val second = block.copy(detectedStart = end + 3600, start = end + 3600, end = end + 7200)
        val actions = SleepActions(readerIntegrated = true, call = { op, args ->
            calls.add(op)
            val wire = JSONObject(args)
            assertEquals(scope.owner, wire.getString("deviceId"))
            assertEquals(date.toString(), wire.getString("nightDate"))
            when (op) {
                "sleep.confirmWake" -> {
                    assertEquals("${scope.owner}:${block.detectedStart}", wire.getString("sessionId"))
                    assertTrue(Regex(""""endEpochMs":${end * 1000}(?=[,}])""").containsMatchIn(args))
                }
                "sleep.mergeSplit" -> {
                    val ids = wire.getJSONArray("sessionIds")
                    assertEquals(listOf(block.id, second.id), (0 until ids.length()).map(ids::getString))
                }
            }
            if (op == "sleep.listOverrides") """{"wakeConfirm":null,"splitMerge":{"version":1,"deviceId":"${scope.owner}","nightDate":"$date","createdAtEpochMs":1,"sessionIds":["${block.id}","${second.id}"]}}""" else """{"ok":true}"""
        }, refresh = { refreshed.add(it) })
        assertEquals(SleepActions.Result.Saved, actions.confirm(block))
        assertEquals(SleepActions.Result.Saved, actions.clear(scope))
        assertEquals(SleepActions.Result.Saved, actions.merge(scope, listOf(block, second)))
        assertEquals(SleepActions.Result.Saved, actions.unmerge(scope))
        assertEquals(SleepActions.Result.Overrides(null, true), actions.list(scope))
        assertEquals(listOf("sleep.confirmWake","sleep.clearWakeConfirm","sleep.mergeSplit","sleep.unmergeSplit","sleep.listOverrides"), calls)
        assertEquals(List(4) { date }, refreshed)
    }

    @Test fun rejectsInvalidWireInputsBeforeCallingCore() = runBlocking {
        val actions = SleepActions(readerIntegrated = true, call = { _, _ -> error("invalid request reached core") }, refresh = { error("refresh") })
        val invalid = SleepActions.Result.Failure(SleepActions.Error.InvalidArguments)
        assertEquals(invalid, actions.confirm(block.copy(end = 0)))
        assertEquals(invalid, actions.confirm(block.copy(end = Long.MAX_VALUE)))
        assertEquals(invalid, actions.merge(scope, listOf(block, block)))
        assertEquals(invalid, actions.merge(scope, List(65) { block.copy(detectedStart = it.toLong()) }))
        assertEquals(invalid, actions.clear(scope.copy(owner = "\uD800")))
    }

    @Test fun everyErrorAndUnacknowledgedReplyPreservesRevision() = runBlocking {
        var reply: String? = null
        val actions = SleepActions(readerIntegrated = true, call = { _, _ -> reply }, refresh = { error("unexpected refresh") })
        for (reason in SleepActions.Error.entries) {
            reply = """{"error":"${reason.wire}"}"""
            assertEquals(SleepActions.Result.Failure(reason), actions.confirm(block))
        }
        for (bad in listOf("""{"ok":"true"}""", """{"ok":false}""", "bad")) {
            reply = bad
            assertEquals(SleepActions.Result.Failure(SleepActions.Error.StoreFailed), actions.unmerge(scope))
        }
        reply = null
        assertEquals(SleepActions.Result.Failure(SleepActions.Error.NoStore), actions.list(scope))
    }

    @Test fun defaultGateAndFiveMinuteRuleControlTheActualButtons() = runBlocking {
        val endMs = block.end * 1000
        val wire = """{"wakeConfirm":{"version":1,"deviceId":"${scope.owner}","nightDate":"$date","sessionId":"${block.id}","confirmedEndEpochMs":$endMs,"confirmedAtEpochMs":22},"splitMerge":null}"""
        val actions = SleepActions(readerIntegrated = true, call = { _, _ -> wire })
        val overrides = actions.list(scope)
        fun night(wake: SleepActions.Block) = NightActions(listOf(block.copy(detectedStart = 9, end = block.start), wake), overrides, wake)
        assertTrue(SleepActions.shared.readerIntegrated)
        val hidden = SleepActions(readerIntegrated = false)
        assertFalse(hidden.readerIntegrated)
        assertTrue(hidden.controls(night(block), true, true).isEmpty())
        assertTrue(hidden.controls(night(block), false, true).isEmpty())
        assertEquals(setOf(SleepControl.Merge), actions.controls(night(block), false, false))
        assertEquals(setOf(SleepControl.Clear), actions.controls(night(block.copy(end = block.end + 300)), true, true))
        val cleared = night(block).copy(overrides = SleepActions.Result.Overrides(null, false))
        assertEquals(setOf(SleepControl.Process), actions.controls(cleared, true, true))
        assertTrue(actions.controls(cleared, true, false).isEmpty())
        assertTrue(actions.controls(cleared.copy(blocks = listOf(block)), false, false).isEmpty())
        val merged = cleared.copy(overrides = SleepActions.Result.Overrides(null, true))
        assertEquals(setOf(SleepControl.Unmerge), actions.controls(merged, false, false))
        val stale = setOf(SleepControl.Process, SleepControl.Clear)
        assertEquals(stale, actions.controls(night(block.copy(end = block.end + 360)), true, true))
        assertEquals(stale, actions.controls(night(block.copy(detectedStart = block.detectedStart + 1)), true, true))
    }

    @Test fun malformedRepliesNeverInvalidateAndInvalidRecordsAreNotAbsent() = runBlocking {
        var raw = ""
        val actions = SleepActions(readerIntegrated = true, call = { _, _ -> raw }, refresh = { error("unexpected refresh") })
        val failure = SleepActions.Result.Failure(SleepActions.Error.StoreFailed)
        for (s in listOf("""{"ok":true} trailing""", """{"ok":false,"\u006fk":true}""",
            """{"ok":true,"obj":{"x":1,"x":2}}""", """{'ok':true}""", """{"ok":true,}""", """[{"ok":true}]""",
            """{"ok":true,"x":"\z"}""", """{"ok":true,"x":01}""")) {
            raw = s
            assertEquals(s, failure, actions.clear(scope))
        }
        for (s in listOf("""{"wakeConfirm":false,"splitMerge":[]}""", """{"wakeConfirm":{},"splitMerge":null}""",
            """{"wakeConfirm":null,"splitMerge":{"version":1}}""", """{"wakeConfirm":null}""",
            """{"wakeConfirm":null,"splitMerge":{"version":1,"deviceId":"${scope.owner}","nightDate":"$date","createdAtEpochMs":123,"sessionIds":["${block.id}","${block.id}"]}}""",
            """{"wakeConfirm":{"version":1,"deviceId":"foreign","nightDate":"$date","sessionId":"${block.id}","confirmedEndEpochMs":1,"confirmedAtEpochMs":1},"splitMerge":null}""")) {
            raw = s
            assertEquals(s, failure, actions.list(scope))
        }
        raw = """{"wakeConfirm":null,"splitMerge":null}"""
        assertEquals(SleepActions.Result.Overrides(null, false), actions.list(scope))
    }

    @Test fun unicodeOwnersAndSessionIdsCrossTheOutboundJniBoundaryAsAscii() = runBlocking {
        val owner = "sample:\"\\😀"
        val b = block.copy(scope = scope.copy(owner = owner))
        val actions = SleepActions(readerIntegrated = true, call = { _, payload ->
            assertTrue(payload.all { it.code in 32..126 })
            assertTrue(payload.contains("\\uD83D\\uDE00"))
            val decoded = JSONObject(payload)
            assertEquals(owner, decoded.getString("deviceId"))
            assertEquals(b.id, decoded.getString("sessionId"))
            """{"ok":true}"""
        }, refresh = {})
        assertEquals(SleepActions.Result.Saved, actions.confirm(b))
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    @org.robolectric.annotation.Config(shadows = [OfflineFonts::class], instrumentedPackages = ["androidx.core.content.res"])
    @Test fun composedSleepControlsDispatchOnlyAfterPreviewAndAllowStaleReconfirmation() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val calls = LinkedBlockingQueue<String>()
            val wakeWrites = LinkedBlockingQueue<String>()
            val enabled = SleepActions(readerIntegrated = true, call = { op, payload ->
                if (op == "sleep.listOverrides") """{"wakeConfirm":null,"splitMerge":null}""" else {
                    if (op == "sleep.confirmWake") wakeWrites.add(payload)
                    calls.add(op)
                    """{"ok":true}"""
                }
            }, refresh = {})
            val zone = ZoneId.of("UTC")
            val dayStart = date.atStartOfDay(zone).toEpochSecond()
            val imported = SleepSession(deviceId = "sample", startTs = dayStart - 3600, endTs = dayStart + 7 * 3600,
                efficiency = null, restingHr = null, avgHrv = null, stagesJSON = null)
            val nap = imported.copy(deviceId = "sample-noop", startTs = dayStart + 12 * 3600,
                startTsAdjusted = dayStart + 12 * 3600 + 60, endTs = dayStart + 13 * 3600, userEdited = true,
                stagesJSON = """{"asleep":59}""")
            val suppressed = nap.copy(startTs = dayStart + 8 * 3600, endTs = dayStart + 15 * 3600, userEdited = false)
            val canonical = listOf(imported.startTs to imported.endTs, nap.startTsAdjusted!! to nap.endTs)
            val selected = runBlocking {
                loadNightActions(date, zone, canonical, CoreRead.WakeTarget("sample:${imported.startTs}", imported.endTs), enabled) { computed, from, to ->
                    assertEquals(dayStart - 86_400, from)
                    assertEquals(dayStart + 2 * 86_400, to)
                    if (computed) listOf(suppressed, nap) else listOf(imported)
                }
            }.single { it.containsWakeCandidate }
            assertEquals(imported.deviceId, selected.blocks.single().scope.owner)
            val actions = mutableStateOf(SleepActions(readerIntegrated = false))
            val second = block.copy(detectedStart = end + 600, start = end + 600, end = end + 1200)
            val records = mutableStateOf(SleepActions.Result.Overrides(null, false))
            val wakeSlot = mutableStateOf(true)
            val activity = host.get()
            activity.setContent {
                val night = if (wakeSlot.value) selected.copy(overrides = records.value)
                    else NightActions(listOf(block, second), records.value)
                GooseSleepActions(night, wakeSlot.value, true, actions.value)
            }
            fun nodes(): List<SemanticsNode> {
                shadowOf(Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
                val root = activity.window.decorView.allViews.filterIsInstance<RootForTest>().single()
                root.measureAndLayoutForTest()
                fun visit(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::visit)
                return visit(root.semanticsOwner.rootSemanticsNode)
            }
            fun find(label: String) = nodes().find { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
            }
            fun click(label: String) {
                val button = requireNotNull(find(label)) { label }
                assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
                shadowOf(Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
            }
            fun expectCall(op: String) {
                assertEquals(op, calls.poll(2, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
            }
            assertNull(find("Process now"))
            actions.value = enabled
            records.value = SleepActions.Result.Overrides(SleepActions.WakeConfirmation(selected.blocks.single().id, (imported.endTs - 360) * 1000), false)
            click("Process now")
            expectCall("sleep.confirmWake")
            val wake = JSONObject(wakeWrites.remove())
            assertEquals(imported.deviceId, wake.getString("deviceId"))
            assertEquals("${imported.deviceId}:${imported.startTs}", wake.getString("sessionId"))
            assertEquals(imported.endTs * 1000, wake.getLong("endEpochMs"))
            click("Clear confirmation")
            expectCall("sleep.clearWakeConfirm")
            wakeSlot.value = false
            click("Merge split sleep")
            assertTrue(calls.isEmpty())
            assertNotNull(find("Gap · 10 min"))
            click("Confirm merge")
            expectCall("sleep.mergeSplit")
            records.value = SleepActions.Result.Overrides(null, true)
            click("Unmerge")
            expectCall("sleep.unmergeSplit")
        } finally {
            host.pause().stop().destroy()
            // Send pending global snapshot notifications and drain the main looper before Robolectric resets it (D48-2).
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    // The offline test variant omits bundled fonts. Use the platform typeface for semantics tests.
    @org.robolectric.annotation.Implements(value = androidx.core.content.res.ResourcesCompat::class, isInAndroidSdk = false)
    class OfflineFonts {
        companion object {
            @JvmStatic @org.robolectric.annotation.Implementation
            fun getFont(context: android.content.Context, id: Int): android.graphics.Typeface = android.graphics.Typeface.DEFAULT
        }
    }
}
