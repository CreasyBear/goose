package com.noop.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.os.Looper
import com.noop.ble.gatt.GattOps
import com.noop.ble.link.LinkInput
import com.noop.prefs.NoopPrefs
import com.noop.protocol.DeviceFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/**
 * These lines exist to make one specific field state readable — a 5/MG streaming live HR while banking
 * nothing — so the tests assert the DISTINCTIONS a reader depends on, not the prose around them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StalledLinkDiagnosticsTest {

    // ---- helloDeferredByExplicitBondLine ------------------------------------------------------

    /**
     * One deferral is the experiment behaving as designed; a run of them is the permanent state. If both
     * rendered the same, the line would be decoration — this is the distinction it exists to draw.
     */
    @Test
    fun `a single deferral does not claim the permanent state`() {
        val once = helloDeferredByExplicitBondLine(1, overrideOptedIn = false, overrideAttempts = 0)
        assertTrue(once.contains("Deferred once so far"))
        assertFalse("a single deferral must not assert permanence", once.contains("consecutive connects"))
        assertFalse(once.contains("SMP 0x05"))
    }

    @Test
    fun `a run of deferrals names the permanent state and both escapes`() {
        val many = helloDeferredByExplicitBondLine(47, overrideOptedIn = false, overrideAttempts = 0)
        assertTrue(many.contains("47 consecutive connects"))
        assertTrue("the cause must be named, not implied", many.contains("SMP 0x05"))
        // Both remedies, because either one alone leaves a reader stuck.
        assertTrue(many.contains("pairing experiment OFF"))
        assertTrue(many.contains("hello override ON"))
        // The consequence that actually costs data is the un-clocked strap, not the missing sync.
        assertTrue(many.contains("does not persist its own sensor data to flash"))
    }

    /**
     * The #1635 rule in CLAUDE.md: a diagnostic may only assert what it can attribute. SMP 0x05 is not
     * observable from this process — it needs an HCI capture — so the line must mark it as the cited
     * cause and keep the locally measured facts separate. A future edit that collapses the two into a
     * flat "the strap refuses pairing" fails here, which is the point.
     */
    @Test
    fun `the cited cause is not asserted as observed on this link`() {
        val many = helloDeferredByExplicitBondLine(47, overrideOptedIn = false, overrideAttempts = 0)
        assertTrue("what was measured must be labelled as such", many.contains("Observed on this link:"))
        assertTrue("the cited cause must be hedged", many.contains("only an HCI capture can confirm it HERE"))
        // The consequence, unlike the cause, IS local and may be stated flatly.
        assertTrue(many.contains("local and certain"))
    }

    /**
     * The paragraph fires once per CONNECT on a path documented to loop (57 cycles in an hour), so the
     * full text is one-shot and later occurrences must stay countable but terse. If the short form
     * dropped the count it would be unreadable; if it kept the paragraph it would bury the capture.
     */
    @Test
    fun `the repeat form keeps the count but drops the guidance`() {
        val terse = helloDeferredByExplicitBondLine(9, overrideOptedIn = false, overrideAttempts = 0,
                                                    full = false)
        assertTrue("the count is the point of the repeat", terse.contains("9 consecutive connects"))
        assertTrue(terse.contains("see the first occurrence above"))
        assertFalse("advice already given must not repeat", terse.contains("pairing experiment OFF"))
        assertFalse(terse.contains("SMP 0x05"))
        // A FIRST occurrence is unaffected by the flag: there is no guidance to suppress yet.
        val firstShort = helloDeferredByExplicitBondLine(1, false, 0, full = false)
        assertTrue(firstShort.contains("Deferred once so far"))
    }

    /**
     * A spent override must not read as an untried option — that is the `didBond`-reader trap pointed at
     * the log: a reader who sees "override on" stops looking for why no hello went out.
     */
    @Test
    fun `override state distinguishes off from on from spent`() {
        val off = helloDeferredByExplicitBondLine(3, overrideOptedIn = false, overrideAttempts = 0)
        val on = helloDeferredByExplicitBondLine(3, overrideOptedIn = true, overrideAttempts = 2)
        val spent = helloDeferredByExplicitBondLine(3, overrideOptedIn = true, overrideAttempts = 6)
        assertTrue(off.contains("experiment ON, hello override off"))
        assertTrue(on.contains("experiment ON, hello override on (2/6 used)"))
        assertTrue(spent.contains("experiment ON, hello override SPENT (6/6)"))
        assertFalse("a spent override must not read as active", spent.contains("override on ("))
        // The sentence names the EXPERIMENT; the parenthetical must not report only the OTHER switch.
        for (line in listOf(off, on, spent)) {
            assertTrue("both switches must be named: $line", line.contains("experiment ON"))
        }
    }

    /** The boundary is the cap itself: the attempt that spends the budget is the last permitted one. */
    @Test
    fun `the override reads spent exactly at the cap`() {
        assertTrue(helloDeferredByExplicitBondLine(3, true, HELLO_OVERRIDE_MAX_ATTEMPTS - 1).contains("override on"))
        assertTrue(helloDeferredByExplicitBondLine(3, true, HELLO_OVERRIDE_MAX_ATTEMPTS).contains("override SPENT"))
    }

    // ---- backfillDeferredLine -----------------------------------------------------------------

    /**
     * The unreachable case — WHOOP5, unbonded, no hello ever written — is the one that needs explaining,
     * and it must not be claimed for any other combination or the sentence stops meaning anything.
     */
    @Test
    fun `only the structurally unreachable case gets the explanation`() {
        val unreachable = backfillDeferredLine("WHOOP5", false, false, true, 3, 42_000L)
        assertTrue(unreachable.contains("No hello was written on this link"))
        assertTrue(unreachable.contains("didBond cannot become true"))
        assertTrue(unreachable.contains("SET_CLOCK rides the same handshake tail"))

        // A hello WAS written and went unanswered: a different problem with a different fix.
        assertFalse(backfillDeferredLine("WHOOP5", false, true, true, 3, 42_000L)
            .contains("No hello was written"))
        // WHOOP4 does not gate the handshake on didBond at all.
        assertFalse(backfillDeferredLine("WHOOP4", false, false, false, 1, 5_000L)
            .contains("No hello was written"))
        // Already bonded: the gate is about to open.
        assertFalse(backfillDeferredLine("WHOOP5", true, true, false, 1, 5_000L)
            .contains("No hello was written"))
    }

    @Test
    fun `the state that decided it is all present`() {
        val line = backfillDeferredLine("WHOOP5", false, false, true, 3, 42_000L)
        assertTrue(line.contains("family=WHOOP5"))
        assertTrue(line.contains("didBond=false"))
        assertTrue(line.contains("helloWrittenThisLink=false"))
        assertTrue(line.contains("bondRequestedThisLink=true"))
        assertTrue(line.contains("deferrals=3"))
        assertTrue(line.contains("sinceConnect=42s"))
    }

    /**
     * `connectedFamily` defaults to WHOOP4 and otherwise holds the PREVIOUS link's value, so before
     * service discovery it is a guess. Printing a guess would break the same rule the hello line follows
     * — and a guess of WHOOP4 would suppress the explanation on exactly the 5/MG this was built for.
     */
    @Test
    fun `an unestablished family is not guessed and gets no explanation`() {
        val line = backfillDeferredLine(null, false, false, true, 1, 5_000L)
        assertTrue(line.contains("family=unestablished"))
        assertFalse("a guessed family must not appear", line.contains("family=WHOOP4"))
        assertFalse("the explanation must not ride on an unknown family",
                    line.contains("No hello was written"))
    }

    /** An unknown connect time must render as unknown, never as 0s — which would read as "just now". */
    @Test
    fun `an unknown connect time is not reported as zero seconds`() {
        assertTrue(backfillDeferredLine("WHOOP5", false, false, true, 1, -1L).contains("sinceConnect=?"))
        assertTrue(backfillDeferredLine("WHOOP5", false, false, true, 1, 0L).contains("sinceConnect=0s"))
    }

    // ---- #1802: unbonded-offload probe discoverability ---------------------------------------

    /**
     * The structural-unreachable case with the probe NOT opted in and NOT retired is the one where the
     * hint matters most: the diagnostic reads as hopeless, but the probe can test exactly this state.
     * The line must name the toggle and say what it does, without promising an answer.
     */
    @Test
    fun `the unreachable case names the probe toggle when not opted in`() {
        val line = backfillDeferredLine(
            "WHOOP5", false, false, true, 3, 42_000L,
            unbondedProbeOptedIn = false, unbondedProbeRetired = false,
        )
        assertTrue(line, line.contains("Try history sync without pairing"))
        assertTrue(line, line.contains("Test Centre"))
        assertTrue(line, line.contains("SET_CLOCK"))
    }

    /**
     * When the probe IS opted in, its own lines report what it found — the deferral line must not
     * duplicate that. The hint is only for the user who has NOT turned it on.
     */
    @Test
    fun `the probe hint is suppressed when the probe is opted in`() {
        val line = backfillDeferredLine(
            "WHOOP5", false, false, true, 3, 42_000L,
            unbondedProbeOptedIn = true, unbondedProbeRetired = false,
        )
        assertFalse(line, line.contains("Try history sync without pairing"))
    }

    /**
     * When the probe has retired (latched refusal or spent silence budget), the hint says so and names
     * the ONE action that exists: turning the switch on.
     *
     * Reaching that branch proves the switch is off, because the opted-in case short-circuits to an
     * empty hint, so the old "turn it off and on" was advice only an opted-IN reader could follow and
     * no reader of this sentence ever is. A field log showed the probe skipped for "the experiment is
     * off" on the same link this line called retired.
     */
    @Test
    fun `the probe hint names the retry path when retired`() {
        val line = backfillDeferredLine(
            "WHOOP5", false, false, true, 3, 42_000L,
            unbondedProbeOptedIn = false, unbondedProbeRetired = true,
        )
        assertTrue(line, line.contains("retired"))
        assertTrue(line, line.contains("turning it ON"))
        assertFalse(line, line.contains("turn it off and on"))
        assertTrue(line, line.contains("#1804"))
    }

    /**
     * The probe hint must NOT appear on the non-unreachable cases — a WHOOP4 or a hello that was
     * written and went unanswered is a different problem with a different fix.
     */
    @Test
    fun `the probe hint only appears on the structural-unreachable case`() {
        // WHOOP4: no probe, no hint
        assertFalse(backfillDeferredLine(
            "WHOOP4", false, false, false, 1, 5_000L,
            unbondedProbeOptedIn = false, unbondedProbeRetired = false,
        ).contains("Try history sync without pairing"))
        // Hello written but unanswered: different problem
        assertFalse(backfillDeferredLine(
            "WHOOP5", false, true, true, 3, 42_000L,
            unbondedProbeOptedIn = false, unbondedProbeRetired = false,
        ).contains("Try history sync without pairing"))
    }

    /**
     * The default values (not opted in, not retired) preserve the old behaviour for callers that
     * have not been updated — the hint appears on the unreachable case.
     */
    @Test
    fun `default probe params preserve the old unreachable behaviour plus the hint`() {
        val line = backfillDeferredLine("WHOOP5", false, false, true, 3, 42_000L)
        assertTrue(line, line.contains("No hello was written"))
        assertTrue(line, line.contains("Try history sync without pairing"))
    }

    // ---- liveInsertFailedLine -----------------------------------------------------------------

    /**
     * Two live transports fail independently (#1118). A line that did not say which would leave a reader
     * unable to separate one dead transport from a dead store — the first fork in the diagnosis.
     */
    @Test
    fun `the failing transport is named`() {
        assertTrue(liveInsertFailedLine("live-standard", "E", null, 1, 1, 1).contains("on live-standard"))
        assertTrue(liveInsertFailedLine("live-realtime", "E", null, 1, 1, 1).contains("on live-realtime"))
    }

    @Test
    fun `one failure reads as transient and a run reads as not recovering`() {
        val once = liveInsertFailedLine("live-standard", "SQLiteFullException", "database or disk is full", 12, 13, 1)
        assertTrue(once.contains("Re-buffered for the next cadence"))
        assertFalse(once.contains("consecutive failures"))

        val many = liveInsertFailedLine("live-standard", "SQLiteFullException", "database or disk is full", 12, 13, 9)
        assertTrue(many.contains("9 consecutive failures"))
        assertTrue(many.contains("not recovering them"))
    }

    /**
     * Whole-line equality against the SAME literal the Swift `LivePersistTraceTests` pins, not `contains`.
     * The two platforms emit this line into logs meant to be read beside each other, and every
     * `contains` check above would still pass with a stray space or a moved clause. This is the
     * assertion that actually holds them together.
     *
     * ASCII only: the 200-char bound is Kotlin `take` (UTF-16) vs Swift `prefix` (graphemes). Store
     * errors are ASCII, which is what this oracle covers. It is not a Unicode truncation twin.
     */
    @Test
    fun `the whole line matches the Swift rendering byte for byte`() {
        assertEquals(
            "Live persist FAILED on live-standard — SQLiteFullException: database or disk is full" +
                " (hr=12 rr=13). 9 consecutive failures — these rows are not landing and the re-buffer" +
                " is not recovering them.",
            liveInsertFailedLine("live-standard", "SQLiteFullException", "database or disk is full",
                                 hrFrames = 12, rrFrames = 13, consecutiveFailures = 9),
        )
        assertEquals(
            "Live persist FAILED on live-realtime — IllegalStateException (hr=0 rr=4)." +
                " Re-buffered for the next cadence.",
            liveInsertFailedLine("live-realtime", "IllegalStateException", null,
                                 hrFrames = 0, rrFrames = 4, consecutiveFailures = 1),
        )
    }

    /** The message distinguishes the useful cases; the class alone rarely does. */
    @Test
    fun `the throwable message survives and is bounded`() {
        val line = liveInsertFailedLine("live-realtime", "IllegalStateException", "x".repeat(500), 1, 2, 1)
        assertTrue(line.contains("IllegalStateException"))
        assertTrue(line.contains("x".repeat(200)))
        assertFalse("an unbounded message would swamp the capture", line.contains("x".repeat(201)))
    }

    @Test
    fun `a blank or absent message does not leave a dangling separator`() {
        assertFalse(liveInsertFailedLine("live-realtime", "IllegalStateException", null, 1, 2, 1).contains(": ("))
        assertFalse(liveInsertFailedLine("live-realtime", "IllegalStateException", "   ", 1, 2, 1).contains(": ("))
    }

    // ---- shouldEmitLiveInsertFailure ----------------------------------------------------------

    /**
     * The first failure is the one most worth having. Treating "never emitted" as "just emitted" would
     * silence exactly the case this was built for, so the zero case is asserted rather than assumed.
     */
    @Test
    fun `the first failure always emits`() {
        assertTrue(shouldEmitLiveInsertFailure(lastEmitMs = 0L, nowMs = 1_000L))
        assertTrue(shouldEmitLiveInsertFailure(lastEmitMs = -5L, nowMs = 1_000L))
    }

    @Test
    fun `the gap is honoured at its boundary`() {
        assertFalse(shouldEmitLiveInsertFailure(lastEmitMs = 1_000L, nowMs = 60_999L))
        assertTrue(shouldEmitLiveInsertFailure(lastEmitMs = 1_000L, nowMs = 61_000L))
    }

    /**
     * A clock that steps backwards must not latch the line off. Comparing only forwards would strand
     * `lastEmitMs` in the future and silence the line until real time caught up — for a large step,
     * indefinitely. This is the assertion that forced the guard: the naive version fails it.
     */
    @Test
    fun `a backwards clock emits rather than latching off`() {
        assertTrue(shouldEmitLiveInsertFailure(lastEmitMs = 10_000L, nowMs = 5_000L))
        assertTrue(shouldEmitLiveInsertFailure(lastEmitMs = Long.MAX_VALUE / 2, nowMs = 1_000L))
    }

    // ---- caller-side behavioral contracts ------------------------------------------------------

    private class ControllableGattOps(
        private val acceptWrites: Boolean = true,
        val writes: MutableList<ByteArray> = mutableListOf(),
    ) : GattOps {
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            if (acceptWrites) writes += value.copyOf()
            return acceptWrites
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = true
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun makeClient(
        acceptWrites: Boolean = true,
        writes: MutableList<ByteArray> = mutableListOf(),
        addr: String = "AA:BB:CC:DD:EE:30",
    ): Triple<WhoopBleClient, BluetoothGatt, BluetoothGattCharacteristic> {
        val ctx = RuntimeEnvironment.getApplication()
        shadowOf(ctx).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val client = WhoopBleClient(
            ctx,
            SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "synthetic-stalled-link",
            bleLooper = Looper.getMainLooper(),
        )
        client.historyCore = HistoryCoreStandIn()
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addr)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        val cmd = BluetoothGattCharacteristic(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            0,
        )
        client.assembly.link.gatt = gatt
        client.assembly.link.gattOps = ControllableGattOps(acceptWrites, writes)
        client.assembly.capture.cmdCharacteristic = cmd
        client.assembly.link.lastDevice = device
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        client.assembly.linkEvent(LinkInput.GattConnected)
        client.assembly.projection._state.value = client.state.value.copy(connected = true)
        return Triple(client, gatt, cmd)
    }

    @Test
    fun `the backfill line never reports a guessed family`() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()

        // Positive: complete a deferred backfill attempt with an explicitly unestablished device family.
        // Even though connectedFamily defaults to WHOOP4, the diagnostic line reports family=unestablished.
        val (unknownClient, _, _) = makeClient()
        unknownClient.assembly.link.connectedFamily = DeviceFamily.WHOOP4
        unknownClient.assembly.link.familyEstablished = false
        unknownClient.assembly.link.connectHandshakeDone = false
        unknownClient.assembly.beginBackfill()
        assertFalse(unknownClient.assembly.history.backfilling)
        val unknownLogs = unknownClient.exportLogLines()
        assertTrue(unknownLogs.any { it.contains("family=unestablished") })
        assertFalse("must never guess family=WHOOP4 when unestablished", unknownLogs.any { it.contains("family=WHOOP4") })

        // Negative control: set only the resolved family to WHOOP5 and require family=WHOOP5 to appear.
        val (whoop5Client, _, _) = makeClient()
        whoop5Client.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        whoop5Client.assembly.link.familyEstablished = true
        whoop5Client.assembly.link.connectHandshakeDone = false
        whoop5Client.assembly.beginBackfill()
        assertFalse(whoop5Client.assembly.history.backfilling)
        assertTrue(whoop5Client.exportLogLines().any { it.contains("family=WHOOP5") })
    }

    @Test
    fun `a hello is only counted as written after the stack accepts it`() {
        // Positive: transport accepts CLIENT_HELLO write -> helloWrittenThisLink becomes true and writeGeneration advances once.
        val acceptedWrites = mutableListOf<ByteArray>()
        val (acceptedClient, acceptedGatt, acceptedCmd) = makeClient(acceptWrites = true, writes = acceptedWrites)
        acceptedClient.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        assertFalse(acceptedClient.assembly.link.helloWrittenThisLink)
        val genBefore = acceptedClient.assembly.commands.writeGeneration
        acceptedClient.assembly.writeClientHello(acceptedGatt, acceptedCmd)
        assertTrue(acceptedClient.assembly.link.helloWrittenThisLink)
        assertEquals(genBefore + 1, acceptedClient.assembly.commands.writeGeneration)
        assertEquals(1, acceptedWrites.size)

        // Negative control: transport refuses CLIENT_HELLO write -> no hello is counted as accepted.
        val refusedWrites = mutableListOf<ByteArray>()
        val (refusedClient, refusedGatt, refusedCmd) = makeClient(acceptWrites = false, writes = refusedWrites)
        refusedClient.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        val refusedGenBefore = refusedClient.assembly.commands.writeGeneration
        refusedClient.assembly.writeClientHello(refusedGatt, refusedCmd)
        assertFalse(refusedClient.assembly.link.helloWrittenThisLink)
        assertEquals(refusedGenBefore, refusedClient.assembly.commands.writeGeneration)
        assertTrue(refusedWrites.isEmpty())
    }

    @Test
    fun `the deferral run is persisted rather than held in memory`() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        val puffin = PuffinExperiment.from(ctx)
        puffin.explicitBond = true
        puffin.unbondedOffload = false
        puffin.helloDespiteBondRefusal = false

        val addr = "AA:BB:CC:DD:EE:54"
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addr)
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)

        // 1. First client defers hello once and persists run=1 across reset/teardown.
        val (client1, gatt1, _) = makeClient(addr = addr)
        client1.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        client1.assembly.startSession(gatt1)
        assertEquals(1, client1.assembly.helloDeferredRun())
        assertTrue(client1.exportLogLines().any { it.contains("Deferred once so far") })
        client1.assembly.reset()
        assertEquals("reset() must not clear persisted cross-connection deferral run", 1, client1.assembly.helloDeferredRun())

        // 2. Construct a second client on the same isolated preferences: persisted run=1 survives,
        //    and merely accepting a local CLIENT_HELLO write leaves the persisted run unchanged (still >= 1).
        val writes2 = mutableListOf<ByteArray>()
        val (client2, gatt2, cmd2) = makeClient(acceptWrites = true, writes = writes2, addr = addr)
        client2.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        assertEquals(1, client2.assembly.helloDeferredRun())
        client2.assembly.writeClientHello(gatt2, cmd2)
        assertTrue(client2.assembly.link.helloWrittenThisLink)
        assertEquals("local hello write alone must not clear persisted deferral run", 1, client2.assembly.helloDeferredRun())
        // Simulating a second recorded deferral on the persisted counter yields consecutive=2 in exported diagnostics.
        val secondRun = client2.assembly.helloDeferredRun() + 1
        client2.assembly.setHelloDeferredRun(secondRun)
        assertEquals(2, client2.assembly.helloDeferredRun())
        assertTrue(helloDeferredByExplicitBondLine(client2.assembly.helloDeferredRun(), false, 0).contains("2 consecutive connects"))

        // 3. Negative control: deliver a completed encrypted CLIENT_HELLO handshake response on client2.
        //    Persisted run resets to 0, so the next unbonded deferral reports "Deferred once so far" (run=1).
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        client2.assembly.decoder.gattCallback.onCharacteristicWrite(gatt2, cmd2, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertEquals(0, client2.assembly.helloDeferredRun())

        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        val (client3, gatt3, _) = makeClient(addr = addr)
        client3.assembly.link.connectedFamily = DeviceFamily.WHOOP5
        client3.assembly.startSession(gatt3)
        assertEquals(1, client3.assembly.helloDeferredRun())
        assertTrue(client3.exportLogLines().any { it.contains("Deferred once so far") })
    }

    @Test
    fun `the default gap is one minute`() {
        assertEquals(true, shouldEmitLiveInsertFailure(1L, 60_001L))
        assertEquals(false, shouldEmitLiveInsertFailure(1L, 30_000L))
    }
    // Standard-HR transport lines — byte-identical twins of Swift's LivePersistTrace.

    /**
     * The expected strings are copied from the Swift `LivePersistTraceTests`, not regenerated from the
     * Kotlin. That is the point: a twin asserted against its own implementation proves only that the
     * implementation is self-consistent, and these two lines exist so an Android and an Apple log of the
     * same stall compare directly.
     */
    @Test
    fun `host receipt separates accepted and rejected rows`() {
        assertEquals(
            "standard-hr transport host-received hostUnixSec=1750000000" +
                " acceptedHRRows=1 acceptedRRRows=2 rejectedHRRows=0 rejectedRRRows=1" +
                " pendingHRRows=4 pendingRRRows=5",
            standardHrHostReceivedLine(
                hostUnixSeconds = 1_750_000_000,
                acceptedHrRows = 1, acceptedRrRows = 2,
                rejectedHrRows = 0, rejectedRrRows = 1,
                pendingHrRows = 4, pendingRrRows = 5,
            ),
        )
    }

    @Test
    fun `flush success separates offered from actually inserted rows`() {
        assertEquals(
            "standard-hr transport flush-attempt reason=cadence offeredHRRows=4 offeredRRRows=5",
            standardHrFlushAttemptLine(StandardHrFlushReason.CADENCE.raw, 4, 5),
        )
        // Offered 4/5 and inserted 1/2 is the failure that reads like success: the batch was accepted by
        // the call and mostly discarded by the store. Only the store's own count shows it.
        assertEquals(
            "standard-hr transport flush-succeeded reason=cadence offeredHRRows=4 offeredRRRows=5" +
                " insertedHRRows=1 insertedRRRows=2",
            standardHrFlushSucceededLine(StandardHrFlushReason.CADENCE.raw, 4, 5, 1, 2),
        )
    }

    /**
     * The raw values are what the log line carries, so they are the parity surface — not the enum's
     * Kotlin spelling. background and termination have no Android emitter today (the foreground service
     * gives no suspension edge); they exist so the two enums cannot drift apart before one does.
     */
    @Test
    fun `the flush reasons match the Swift raw values exactly`() {
        assertEquals(
            listOf("cadence", "disconnect", "background", "termination", "explicit"),
            StandardHrFlushReason.entries.map { it.raw },
        )
    }
}
