package com.noop.core

import com.noop.data.PairedDeviceRow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The core's union reads get the same registered WHOOP set the Room fallback reads, archived straps included. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], manifest = org.robolectric.annotation.Config.NONE, application = android.app.Application::class)
class CoreShadowDevicesTest {
    private fun row(id: String, brand: String, status: String) =
        PairedDeviceRow(id = id, brand = brand, model = "", nickname = null, sourceKind = "ble",
                        capabilities = "", status = status, addedAt = 0, lastSeenAt = 0)

    @Test fun coldOpenKeepsIngressAvailableAndReconcilesAbaBeforePublishing() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        CoreRuntime.resetScopeForTest(invoker = { args ->
            events += "devices:" + org.json.JSONObject(args).getString("active")
            """{"ok":true}"""
        })
        StrapNativeSession.followActive("a")
        val open = java.util.concurrent.FutureTask {
            CoreRuntime.openStoreOnce("stale", start = {
                events += "open:$it"
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                true
            }, setFamily = { events += "family:$it" }, resetTally = { events += "reset" })
        }
        Thread(open).start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            StrapNativeSession.family(true)
            StrapNativeSession.resetTally()
            StrapNativeSession.followActive("b")
            StrapNativeSession.followActive("a")
            val receipt = StrapNativeSession.captureReceiptOwner { "a" }
            assertFalse(StrapNativeSession.offerLive(byteArrayOf(1), 1L, true, receipt) { _, _ -> error("early offer") }.offeredToCore)
            release.countDown()
            assertTrue(open.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("open:a", "devices:a", "family:true", "reset"), events)
            assertEquals("a", CoreRuntime.readerScope.activeDeviceId)
            assertFalse(StrapNativeSession.offerLive(byteArrayOf(1), 1L, true, receipt) { _, _ -> true }.offeredToCore)
        } finally {
            release.countDown()
            CoreRuntime.resetScopeForTest()
        }
    }

    @Test fun failedAnalysisKeepsItsResultAcrossALaterCommit() {
        CoreRuntime.resetScopeForTest(started = true, activeId = "a")
        try {
            val firstWaiting = CountDownLatch(1)
            val secondDone = CountDownLatch(1)
            val first = java.util.concurrent.FutureTask<Boolean> {
                CoreRuntime.committedAnalysis("a") { owner ->
                    check(owner == "a")
                    firstWaiting.countDown()
                    check(secondDone.await(5, TimeUnit.SECONDS))
                    false
                }
            }
            thread { first.run() }
            assertTrue(firstWaiting.await(5, TimeUnit.SECONDS))
            val second = java.util.concurrent.FutureTask<Boolean> { CoreRuntime.committedAnalysis("b") { it == "b" } }
            thread { second.run() }
            try { assertTrue(second.get(5, TimeUnit.SECONDS)) } finally { secondDone.countDown() }
            assertFalse(first.get(5, TimeUnit.SECONDS))
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun everyRegisteredWhoopIsHandedOnInRegistryOrderIncludingArchived() {
        val rows = listOf(
            row("whoop-old", "WHOOP", "archived"),
            row("oura-1", "Oura", "paired"),
            row("whoop-new", "whoop", "active"),
        )
        assertEquals(listOf("whoop-old", "whoop-new"), CoreShadowHost.registeredWhoopIds(rows))
    }

    @Test fun theArgumentsCarryTheListOnlyWhenTheRegistryWasRead() {
        val full = JSONObject(CoreRuntime.devicesArgs("whoop-new", listOf("whoop-old", "whoop-new")))
        assertEquals("whoop-new", full.getString("active"))
        assertEquals(2, full.getJSONArray("registered").length())
        // A strap switch on the Bluetooth thread moves only the active id; the list the core has stays.
        assertFalse(JSONObject(CoreRuntime.devicesArgs("whoop-new", null)).has("registered"))
    }

    @Test fun activeSwitchDuringRegistryReadPreservesBothUpdates() {
        for (hint in listOf(null, "old")) {
            val calls = mutableListOf<JSONObject>()
            CoreRuntime.resetScopeForTest(started = true, activeId = "old", invoker = {
                calls += JSONObject(it)
                """{"ok":true}"""
            })
            try {
                CoreRuntime.followDevices(hint) {
                    StrapNativeSession.followActive("new")
                    listOf("new", "archived")
                }
                assertEquals("new", CoreRuntime.readerScope.activeDeviceId)
                assertEquals(CoreRuntime.hashRegisteredSources(listOf("new", "archived")), CoreRuntime.readerScope.registeredSourcesHash)
                assertEquals(listOf("new", ""), calls.map { it.getString("active") })
                assertEquals("archived", calls.last().getJSONArray("registered").getString(1))
            } finally { CoreRuntime.resetScopeForTest() }
        }
    }

    @Test fun readerCallbackHoldsScopeAcrossConcurrentSwitch() {
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = { """{"ok":true}""" })
        try {
            val entered = CountDownLatch(1)
            val switcher = thread(start = false) {
                entered.countDown()
                StrapNativeSession.followActive("b")
            }
            val read = CoreRuntime.withReaderScope { snapshot ->
                switcher.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (switcher.isAlive && switcher.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield()
                }
                assertEquals(Thread.State.BLOCKED, switcher.state)
                assertEquals(snapshot, CoreRuntime.readerScopeSnapshot())
                snapshot.scope.activeDeviceId
            }
            switcher.join(5_000)
            assertFalse(switcher.isAlive)
            assertEquals("a", read)
            assertEquals("b", CoreRuntime.readerScopeSnapshot().scope.activeDeviceId)
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun delayedSelectionRefreshCannotRestoreItsFormerActiveWriter() {
        val active = mutableListOf<String>()
        CoreRuntime.resetScopeForTest(started = true, invoker = {
            JSONObject(it).getString("active").takeIf(String::isNotEmpty)?.let(active::add)
            """{"ok":true}"""
        })
        try {
            StrapNativeSession.followActive("a")
            StrapNativeSession.followActive("b")
            CoreShadowHost.followDevices(org.robolectric.RuntimeEnvironment.getApplication(), "a")
            assertEquals(listOf("a", "b"), active)
            assertEquals("b", CoreRuntime.readerScope.activeDeviceId)
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun failedNativeSelectionCanBeRetriedWithoutRestoringTheCallersOldId() {
        val attempts = mutableListOf<String>()
        CoreRuntime.resetScopeForTest(started = true, activeId = "a", invoker = {
            attempts += JSONObject(it).getString("active")
            JSONObject().put("ok", attempts.size > 1).toString()
        })
        try {
            StrapNativeSession.followActive("b")
            assertEquals("a", CoreRuntime.readerScope.activeDeviceId)
            CoreRuntime.followDevices("a") { listOf("b") }
            assertEquals(listOf("b", "b"), attempts)
            assertEquals("b", CoreRuntime.readerScope.activeDeviceId)
        } finally { CoreRuntime.resetScopeForTest() }
    }

    @Test fun laterRegistryReadWinsEvenIfEarlierReadFinishesLast() {
        val calls = mutableListOf<JSONObject>()
        CoreRuntime.resetScopeForTest(started = true, invoker = {
            calls += JSONObject(it)
            """{"ok":true}"""
        })
        try {
            CoreRuntime.followDevices(null) {
                CoreRuntime.followDevices(null) { listOf("new") }
                listOf("old")
            }
            assertEquals("new", calls.single().getJSONArray("registered").getString(0))
            assertEquals(CoreRuntime.hashRegisteredSources(listOf("new")), CoreRuntime.readerScope.registeredSourcesHash)
        } finally { CoreRuntime.resetScopeForTest() }
    }
}
