package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.noop.protocol.Whoop5Ecg
import com.noop.protocol.Whoop5RawImu
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Reassembler
import com.noop.protocol.SetClockPayload
import com.noop.protocol.Whoop5Variant
import com.noop.protocol.WhoopGattServiceFamily
import com.noop.protocol.whoopGattScanDecision
import com.noop.core.StrapNativeSession
import com.noop.core.StrapActiveSelection
import com.noop.core.StrapReceiptOwner
import com.noop.core.CoreBle
import com.noop.analytics.ConnectionReadout
import com.noop.prefs.NoopPrefs
import com.noop.ui.NotifPrefs
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.GattQueue
import com.noop.ble.link.LinkCccdRecovery
import com.noop.ble.link.LinkInput
import com.noop.ble.link.LinkReconnectBond
import com.noop.ble.link.LinkReconnectDecision
import com.noop.ble.link.LinkSnapshot
import com.noop.ble.link.LinkTransitionResult

internal data class DisconnectRequest(
    val gatt: BluetoothGatt?, val lookupToken: Long, val releaseGeneration: Long? = null,
)

internal class WhoopLinkConnectionState(private val a: WhoopClientAssembly) {
    // MARK: Android Bluetooth handles.
    internal val bluetoothManager: BluetoothManager? =
        a.context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    internal val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    internal val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    @Volatile internal var gatt: BluetoothGatt? = null

    internal var requestedDisconnect: DisconnectRequest? = null

    @Volatile internal var closingGatt: BluetoothGatt? = null

    internal val linkOpenForTransfers get() = gatt != null && gatt !== closingGatt

    /** Injectable indirection over [gatt]'s raw GATT calls (see [GattOps]). Rebuilt whenever [gatt] is
     *  (re)assigned in [openGatt], cleared in the teardown path alongside `gatt = null`. */
    internal var gattOps: GattOps? = null

    /** #477 battery: gates GATT connection-priority management. DEFAULT OFF, so this whole feature ships
     *  DORMANT - [refreshConnectionPriority] early-returns and issues ZERO new BLE ops, leaving the link
     *  at the stack default (BALANCED) exactly as before. Flip on ONLY after on-strap validation (see
     *  #477); a follow-up wires it to a persisted Settings toggle. [connectionPriorityEnabled] enables the
     *  SAFE half (HIGH during offload/live-HR). The RISKY half (LOW_POWER when idle) is BATTERY-ADAPTIVE:
     *  it engages only when the STRAP is discharging AND at/below [idleThrottleBatteryPct] (0 = never), so
     *  the drop-risk is confined to when the user actually wants power saving. Set on the main looper via
     *  [setConnectionPriorityManagement]. */
    @Volatile internal var connectionPriorityEnabled: Boolean = false

    /** Android-only transport lease for bounded 100 Hz capture and delayed history repair. CoreBluetooth
     * chooses connection parameters itself and exposes no equivalent app-side request. */
    @Volatile internal var rawCapturePriorityApplied: Boolean = false

    /** Battery-% at/below which the LOW_POWER idle throttle engages while the STRAP is discharging;
     *  0 = never (safe half only).
     *
     *  REACHABLE as of #1035, but still OFF by default. `AppViewModel.applyPowerSaving` now passes
     *  `NoopPrefs.idleThrottleBatteryPct` here instead of a hard-coded 0, so #477's validation plan can
     *  finally arm it on a real strap. There is deliberately still NO Settings row: the pref is set
     *  out-of-band on a debug build and CLAMPED to 0 or 10..30 on read, because the two preconditions
     *  below are invisible in a UI and LOW_POWER can drop a link. Default 0 keeps today's behaviour
     *  byte-identical for anyone who has not set it.
     *
     *  Note it ALSO needs [connectionPriorityEnabled], i.e. the Fast history sync toggle, since
     *  [refreshConnectionPriority] early-returns without it. Setting this pref alone does nothing.
     *
     *  Contrast [lowBatteryOffloadPct] below, which the Power saving master drives. Both key on the
     *  STRAP's battery — see [batteryPctAndCharging] — so neither is a lever a user can pull because their
     *  PHONE is draining. That is the gap #1005 runs into (this change does not close it). */
    @Volatile internal var idleThrottleBatteryPct: Int = 0

    /** Frame reassembler for the fragmented custom notify chars (port of Reassembler). Reassigned per
     *  connection with the detected family — WHOOP5/MG frames use a different length encoding. */
    internal var reassembler = Reassembler()

    internal var reassemblyOwner: StrapReceiptOwner? = null

    /** Rolling command sequence byte; incremented before each send. ATOMIC because `send()` is called from
     *  BOTH the GATT binder thread (the connect handshake, offload acks, the bond frame) and the main thread
     *  (user actions - buzz/alarm/rename): a non-atomic `seq++` there let two sends emit the SAME seq byte.
     *  The wire value is `incrementAndGet() and 0xFF` (0..255, wraps). iOS is @MainActor so needs no atomic. */
    internal val seq = AtomicInteger(0)

    /** True once the confirmed-write bond ACK lands (Swift `didBond`). @Volatile: written in a GATT
     *  callback (binder thread on API 26/27) and read in the onBondWatchdog / keepAlive main-looper
     *  timers, so it needs cross-thread visibility. (ryanbr, #1032) */
    @Volatile
    internal var didBond = false

    /** Runs the connect handshake EXACTLY ONCE per connection (Swift `connectHandshakeDone`). @Volatile:
     *  written in a GATT callback (binder thread), read in beginBackfill (main-looper timer). (ryanbr, #1032) */
    @Volatile
    internal var connectHandshakeDone = false

    /** #1635 unbonded offload probe: stage 1 (the puffin CCCD writes) is in flight. @Volatile — set on the
     *  main looper, read in onDescriptorWrite on the binder thread. */
    @Volatile
    internal var unbondedProbeSubscribing = false

    /** #1635: stage 2 is in flight — GET_CLOCK is out and we are listening for a COMMAND_RESPONSE.
     *  @Volatile: cleared on the main looper, read in the notify handler on the binder thread. */
    @Volatile
    internal var unbondedProbeAwaitingReply = false

    /** True once the probe's skip reason has been logged on this link (#1949), so a retried start does
     *  not repeat it. Cleared with the rest of the per-link probe state. */
    @Volatile
    internal var unbondedProbeSkipLogged = false

    /** #1635: the probe has run on THIS link. Separate from [unbondedProbeAwaitingReply] because the
     *  keep-alive drains the same CCCD queue every 30s and would otherwise re-enter the probe's own
     *  completion branch for the life of the connection. */
    internal var unbondedProbeStartedThisLink = false

    /** #1635: the strongest evidence seen this link, never the most recent — REALTIME_DATA follows a
     *  COMMAND_RESPONSE continuously once realtime is armed, and last-one-wins would report "not
     *  answering" about a strap that had just answered. @Volatile: written in the notify handler. */
    @Volatile
    internal var unbondedProbeEvidence = UnbondedProbeEvidence.NONE

    /** #1635: when stage 2's GET_CLOCK went out, so the verdict line can state the wait it actually
     *  waited rather than the one it intended to. */
    internal var unbondedProbeAskedAtMs = 0L

    /** #1635: puffin CCCD writes the stack CONFIRMED this link. A subscribe can also end by being
     *  abandoned after its busy retries, which reaches the same drain-empty branch as a clean one — so the
     *  count, not the branch, is what says the transport is open. @Volatile: incremented in
     *  onDescriptorWrite on the binder thread, read on the main looper. */
    @Volatile
    internal var unbondedProbeSubscribed = 0

    /**
     * #1635: the probe's two scheduled steps as NAMED runnables, so [reset] can cancel them.
     *
     * Anonymous lambdas here were a real race, not a style point. The verdict is posted 8s out and a
     * bouncing link reconnects in about 3 — so an OLD link's timer could fire while a NEW link's probe was
     * mid-question, concluding it early with a "no reply" verdict it never waited for and charging the
     * silence budget for a link that had answered nothing yet. Same instance for the early-success post, so
     * one removeCallbacks cancels every path.
     */
    internal val unbondedProbeVerdictRunnable = Runnable { a.concludeUnbondedProbe() }

    /** #1635: the deferred probe start. Cancellable for the same reason — a stale start would arrive on a
     *  link that never scheduled it. Its own gates would still hold, but a timer that outlives its link is
     *  how surprises get in. */
    internal val unbondedProbeStartRunnable = Runnable { gatt?.let { a.beginUnbondedOffloadProbe(it) } }

    /**
     * #1635: the unbonded DIS read chain is mid-flight.
     *
     * DIS reads and CCCD writes share ONE serialized GATT queue, and a field capture showed why that
     * matters: the probe fired while the chain was still running, every descriptor write came back
     * `writeDescriptor busy`, all four gave up after the shared 8-retry budget, and the link produced no
     * answer at all. The probe had been scheduled on a fixed delay chosen on the reasoning that three
     * seconds was enough separation — on that link the chain was still going at seven.
     */
    internal var disChainInFlight = false

    /** #1635: has the "stopped asking Android to pair" line been printed this process? Same one-shot
     *  latch idiom as [helloOverrideExhaustedLogged] — the reason does not change between links, and the
     *  give-up it reports is persisted, so repeating it every connect would be noise. */
    internal var explicitBondGiveUpLogged = false

    /** #1635: how many times the probe has stood aside for the DIS chain on this link. */
    internal var unbondedProbeDeferrals = 0

    /** #1635: links that subscribed the puffin chars and drew no reply — the silence budget for the
     *  connected strap, read through prefs on every use.
     *
     *  Was a field, and the field was the bug: the foreground service restarts, the count went back to
     *  zero, and the probe bought three more link-killing attempts on a strap that had already answered
     *  the same way three times (18 starts across 24 connects, 31 Aug). Reading it through prefs is a
     *  handful of cheap lookups per link and leaves exactly one source of truth.
     *
     *  Held by [PuffinExperiment] rather than `NoopPrefs`, unlike the refusal latch beside it: the switch's
     *  setter clears these budgets by prefix and can only sweep its own prefs file. */
    internal val unbondedProbeSilentLinks: Int
        get() = runCatching {
            PuffinExperiment.from(a.context).unbondedProbeSilentLinks(lastDeviceAddress)
        }.getOrDefault(0)

    /** #1804: consecutive local-teardown (status=22) probe links, persisted per device. A local
     *  teardown is inconclusive about the strap, so it charges THIS budget (with its own larger cap)
     *  rather than the silence budget. Bounded so a strap whose every link is torn down locally does
     *  not retry forever. */
    internal val unbondedProbeInconclusiveLinks: Int
        get() = runCatching {
            PuffinExperiment.from(a.context).unbondedProbeInconclusiveLinks(lastDeviceAddress)
        }.getOrDefault(0)

    /** True when the user asked to disconnect; suppresses the auto-rescan (Swift `intentionalDisconnect`).
     *  Written on the main looper (connect/disconnect/keep-alive bounce) and read on the GATT binder
     *  thread (handleDisconnect), so it must be @Volatile for cross-thread visibility. */
    @Volatile
    internal var intentionalDisconnect = false

    /// The strap family the user chose to pair, remembered so an auto-reconnect after a
    /// dropout re-scans for the same model instead of falling back to WHOOP 4.0.
    internal var selectedModel = WhoopModel.WHOOP4

    /** #1635: one [ScanAdvertisementSummary] line per scan session, not one per discovery burst. */
    internal var advertisementLogged = false

    /** #716: true once the seeded "WHOOP" model has been stamped to the correct family. */
    internal var modelStamped = false

    /// The last device we connected to, kept so an auto-reconnect after a dropout can connect
    /// DIRECTLY to it (autoConnect=true) instead of scanning. A bonded strap the OS still holds (or
    /// that simply isn't advertising) won't appear in a scan — so the old scan-only reconnect looped
    /// "No WHOOP strap found" until the user forced pairing mode (#61). Mirrors macOS, which already
    /// reconnects via retrieveConnectedPeripherals + central.connect before scanning.
    internal var lastDevice: BluetoothDevice? = null

    /** Address of the strap we last connected to — for persisting it + auto-reconnecting on launch (#67). */
    val lastDeviceAddress: String? get() = lastDevice?.address

    /**
     * The model established from THIS connection's discovered service, or null before discovery.
     *
     * The picker is only a request: scan fallback and easy-connect can establish the other family, so
     * persisting the picker beside [lastDeviceAddress] makes the saved pair untrue and feeds that wrong
     * family back into the next direct reconnect (#2068). [familyEstablished] must be read BEFORE
     * [connectedFamily]: it is the volatile publication edge for the family write in service discovery.
     * Kotlin evaluates arguments left to right, so this call preserves that ordering and never exposes
     * the default or the previous link's family as evidence for the current one.
     */
    internal val establishedModel: WhoopModel?
        get() = establishedWhoopModel(familyEstablished, connectedFamily)

    /** #1634: last firmware-gate line logged, so a stable per-connection value is not repeated on every
     *  hello. Cleared in [reset] with the rest of the per-connection state. */
    @Volatile internal var loggedFirmwareGate: String? = null

    /** #1635: when the 5/MG CLIENT_HELLO write was issued, so its completion - or the absence of one -
     *  can be reported with an elapsed time. Null means none is outstanding. Cleared in [reset]. */
    @Volatile internal var clientHelloWriteAtMs: Long? = null

    /** Was a CLIENT_HELLO actually WRITTEN on this link? Distinct from [clientHelloWriteAtMs], which is
     *  cleared the moment the write completes: this stays true for the rest of the connection so a later
     *  backfill deferral can say whether the handshake was ever reachable. Cleared in [reset]. */
    @Volatile internal var helloWrittenThisLink = false

    /** Key for the persisted deferral run. In SharedPreferences rather than memory because the run is the
     *  whole point: one deferral is the experiment working, a long run is the permanent SMP-0x05 state,
     *  and a process restart used to reset the count to 1 and print "expected on the connect that asks"
     *  over a strap that had never once completed a handshake. A field log is usually taken well after
     *  the restart that hid it. */
    internal val helloDeferredKey = "ble.helloDeferredConsecutive"

    /** Whether the deferral's full guidance paragraph has been printed for the CURRENT run. The deferral
     *  fires once per connect on a path documented to loop (57 cycles in an hour, see [HelloSuppression]),
     *  so the paragraph is one-shot per run and later connects log a terse countable line instead. Same
     *  latch idiom as [helloOverrideExhaustedLogged]. Deliberately NOT persisted alongside the run: a new
     *  process should state the guidance once more, because whoever restarted the app is the reader most
     *  likely to need it. */
    @Volatile internal var helloDeferredGuidanceLogged = false

    /** How many times [beginBackfill] has declined on this link, so repeats carry a count instead of
     *  reading as new information each time. Cleared in [reset]. */
    @Volatile internal var backfillDeferralsThisLink = 0

    /** Consecutive live-persist failures per transport, and when each last reported. The live cadence is
     *  seconds, so the lines are rate-limited; the COUNT is what separates a transient the re-buffer
     *  absorbs from a store that is never going to accept these rows.
     *
     *  Kept PER TRANSPORT because the standard 0x2A37 path and the puffin REALTIME_DATA path (#1118)
     *  fail independently — a shared counter would let one path's success reset the other's run and
     *  report a persistent failure as a string of first-failures.
     *
     *  AtomicInteger, unlike the census fields above which are deliberately unsynchronized: those
     *  tolerate a stale read (one duplicate line), but `+=` on a plain Int can LOSE an increment, and
     *  the count here is the entire load-bearing distinction between a transient and a run. The two
     *  flushes can run concurrently on the io scope, so that race is reachable. */
    internal val liveInsertFailuresStd = java.util.concurrent.atomic.AtomicInteger(0)

    internal val liveInsertFailuresRealtime = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile internal var lastStdInsertFailureLogMs = 0L

    /** #2384: when the `HR notify:` line last went out, for [shouldLogStandardHrNotify]. Volatile for the
     *  same reason the stamps beside it are: 0x2A37 notifications arrive on a binder thread. */
    @Volatile internal var lastStandardHrNotifyLogMs = 0L

    @Volatile internal var lastRealtimeInsertFailureLogMs = 0L

    /** T1-2: elapsed realtime (ms) of the last live pushed `BATTERY_LEVEL(3)` event on WHOOP 5/MG
     *  that delivered a battery %. Used by [whoop5BatteryPollDue] to skip redundant `0x2A19` reads
     *  when pushed battery events are arriving. Cleared in [reset]. */
    @Volatile internal var lastBatteryEventAtMs: Long? = null

    /** T1-5: negotiated LE PHY values from `onPhyUpdate` (`BluetoothDevice.PHY_LE_*`), scoped to
     *  the current link and cleared in [reset]. */
    @Volatile internal var negotiatedTxPhy: Int? = null
    @Volatile internal var negotiatedRxPhy: Int? = null

    /** T1-5: true while an `applyPreferredPhy()` LE 2M request is in flight on this link. */
    @Volatile internal var phy2mRequestedThisLink: Boolean = false

    /** T1-5: latched true for this connection once the strap/controller declines our 2M request
     *  (answers 1M or non-success), stopping repeated 2M/1M HCI PHY flips on subsequent offloads. */
    @Volatile internal var phy2mDeclinedThisLink: Boolean = false

    /** #1635: ms since the CLIENT_HELLO write, or null when none is outstanding. Lets the bond-state
     *  observer time a pairing transition against the write that may have triggered it, and report no
     *  elapsed time at all for a transition belonging to some other pairing. */
    val msSinceClientHello: Long?
        get() = clientHelloWriteAtMs?.let { a.diagnostics.diagnosticElapsedClock() - it }

    /** Optional diagnostic hook notified on every [LinkStateMachine] transition or refusal. */
    @Volatile internal var linkTransitionObserver: ((LinkTransitionResult) -> Unit)? = null

    @Volatile internal var familyEstablished = false

    /// The family actually discovered on the connected peripheral. Drives family-aware frame
    /// parsing and gates the WHOOP4-only bond/handshake. Set in onServicesDiscovered.
    /// @Volatile: written on the binder thread at service discovery, read in send() on main (user
    /// actions) to pick the frame family - a stale read would frame a command for the wrong generation.
    @Volatile internal var connectedFamily = DeviceFamily.WHOOP4

    /** True while a scan is active, so we never start a second scan (Android scanner is stateful). */
    internal var scanning = false

    // Android can retain a callback registration after startScan throws or reports ALREADY_STARTED. Keep its
    // cleanup obligation separate from the UI's scan state, which onScanFailed correctly turns off.
    @Volatile internal var activeScan: ScanCallback? = null

    internal val scanCleanup = mutableSetOf<ScanCallback>()

    internal var userRequestedScan = false

    internal var connectScanDeadlineMs = 0L

    /** Fired if a scan finds nothing in [SCAN_TIMEOUT_MS]; stops scanning and explains why. */
    internal val scanTimeoutRunnable = Runnable {
        if (scanning && !a.probes.scanningForList) {
            a.stopScan()
            if (!a.projection._state.value.connected && !a.linkController.snapshot.isDown) a.linkEvent(LinkInput.Disconnected("scan-timeout"))
            a.log("No WHOOP strap found within ${SCAN_TIMEOUT_MS / 1000}s")
            a.projection._state.update { it.copy(
                scanning = false,
                statusNote = "No strap found. Check it's charged and on your wrist, and that the " +
                    "official WHOOP app isn't connected to it (a strap will only pair with one app " +
                    "at a time). Then tap Connect again.",
            ) }
        }
    }

    /** Fired after [SCAN_FALLBACK_DELAY_MS] of a service-filtered scan with no discovery: rotate to the
     *  other WHOOP family in case the persisted preference is stale (after an update/restore). Cancelled
     *  on discovery/connect. Mirrors macOS BLEManager scanFallbackWorkItem. (PR#195) */
    internal val scanFallbackRunnable = Runnable {
        if (scanning && !a.projection._state.value.connected) {
            val fallback = selectedModel.fallbackScanModel
            a.log("No ${selectedModel.displayName} found yet — trying ${fallback.displayName}")
            a.scanFamily(fallback, allowFallback = false)
        }
    }

    internal val releasedHandles = mutableSetOf<BluetoothGatt>()

    internal val closeRevokedLink = Runnable {
        if (gatt != null && gatt === a.deviceCommands.revokedGatt) a.handleDisconnect(BluetoothGatt.GATT_FAILURE)
    }

    internal var staleGattLogged: BluetoothGatt? = null

    /** True while a bonded-device fast-path connect is in flight and no session has been reached —
     *  deliberately NOT in reset() (it must survive into handleDisconnect's stale-bond fallback). */
    internal var bondedDirectAttempt = false

    /** Consecutive OS-bonded direct-connect attempts that died before reaching a real bond. Two in a
     *  row = the strap genuinely wiped its pairing (firmware reset / official WHOOP app re-bond), not a
     *  one-off transient drop — gates the in-app reconnect guide so a single flaky disconnect doesn't
     *  nag the user. Reset to 0 on any genuine bond. (5/MG firmware reset parity, 2026-06) */
    internal var staleDirectFailures = 0

    /** #1635: the stale-pairing clear is once per streak. Cleared by a genuine bond, the event that
     *  proves the phone and the strap agree again. */
    internal var staleBondRemoved = false

    /**
     * Which of OUR OWN paths last tore the link down, and when the current session started (#1020).
     *
     * A local teardown surfaces as GATT status 22 (`GATT_CONN_TERMINATE_LOCAL_HOST`), which the
     * connection trace has always reported as the bare `reason=localTerminate`. At least five paths
     * produce it — the bond watchdog, the keep-alive stall bounce, a user disconnect, releaseStrap, and
     * a safeGatt teardown after a dead binder — and the log could not tell them apart. A report showing
     * thousands of localTerminate reconnects (#1020) therefore could not be diagnosed from the log at
     * all; the existing comment beside the reason string just guesses ("e.g. #971 bond watchdog").
     *
     * Set at each initiating site, cleared when a new session comes up, and printed alongside the
     * reason. @Volatile because the setters run on the main looper and timer callbacks while
     * handleDisconnect reads it from a GATT binder thread on API 26/27.
     */
    @Volatile internal var lastLocalTeardown: String? = null

    /** Wall clock when the current session reached STATE_CONNECTED, for the session-duration readout.
     *  0 until the first connect; set on EVERY connect (not gated on the test mode, which is usually
     *  switched on only after something looks wrong) and never cleared on the way down, so read it only
     *  under a `wasConnected` guard. @Volatile for the same reason as [lastLocalTeardown]. */
    @Volatile internal var connectedAtMs = 0L

    /** Address of the strap whose GATT tree has already been dumped, so the ~30-line enumeration is
     *  emitted once per device rather than once per connect (#1635). Not persisted: a fresh process is
     *  exactly when the tree is worth seeing again, and a strap that changed firmware between runs may
     *  legitimately expose something new. */
    @Volatile
    internal var gattTreeDumpedFor: String? = null

    /** True once `createBond()` has been asked for on THIS link (#1635 explicit-bond experiment). One
     *  attempt per connection: re-issuing while a pairing is in flight gives a system dialog per retry, and
     *  the retry cadence here is seconds. Cleared with the rest of the per-link state on teardown. */
    @Volatile
    internal var explicitBondRequestedThisLink = false

    /** When `createBond()` was asked for, so the bond-state trace can time the pairing (#1635). The trace
     *  otherwise measures only from the CLIENT_HELLO, which this experiment deliberately does not send —
     *  leaving every pairing transition untimed, so a 200ms pairing and an 8s one read identically. */
    @Volatile
    internal var explicitBondRequestedAtMs = 0L

    /** True once a bond-state TRANSITION was logged on this link, so the poll can say whether its reading
     *  agrees with what the receiver heard — or convicts the receiver of hearing nothing (#1635). */
    @Volatile
    internal var sawBondTransitionThisLink = false

    /** Set by an explicit user Connect so the NEXT 5/MG session re-attempts a suppressed CLIENT_HELLO
     *  (#1635). Consumed on use, so it grants exactly one retry: someone who put the strap in pairing mode
     *  gets a fresh attempt, and a strap that still will not answer latches straight back off instead of
     *  resuming the five-second loop the suppression exists to end. */
    @Volatile
    internal var helloRetryRequested = false

    /** Consecutive involuntary reconnect attempts, feeding the capped-exponential [ReconnectBackoff]
     *  (3, 6, 12, 24, 48, 60s…). Replaces the old fixed rescan loop so a strap
     *  that's genuinely out of range stops hammering BLE — the Android twin of the iOS
     *  failedConnectAttempts schedule (BLEManager.swift didFailToConnect, #414). Bumped per scheduled
     *  reconnect; reset to 0 on STATE_CONNECTED and on an explicit user Connect. @Volatile because the
     *  GATT callbacks (where it's read/reset) land on binder-pool threads on API 26/27. (#48, adopt
     *  from ryanbr — reimplemented under NoopApp) */
    @Volatile
    /** #2406: when a PASSIVE reconnect was handed to Android, or null when none is outstanding. The
     *  client does nothing while such a wait runs — no scan, no timer — so without this the log cannot
     *  tell a long wait from the app having stopped trying. Read once, when the link comes up.
     *
     *  Stamped where [passiveLinkReconnectDecision] chooses the passive handoff, NOT wherever
     *  `autoConnect = true` appears: the radio-on re-arm, the two bond-loop probes and the launch
     *  auto-reconnect all pass that flag, and none of them is a wait the app chose to sit out. Another
     *  path can still win the race and bring the link up first, which is why the line says a wait was
     *  OUTSTANDING rather than claiming which connect answered it. */
    internal var passiveReconnectSinceMs: Long? = null

    internal var failedReconnectAttempts = 0

    /** T2-6: whether the strap was still held ACL-connected by another app (e.g. official WHOOP app)
     *  at the last involuntary disconnect. Captured at disconnect time (when OUR GATT is closed),
     *  because `getConnectedDevices(GATT)` on `STATE_CONNECTED` always includes our own link. */
    @Volatile
    internal var lastDisconnectWasAclHeld = false

    // #1030 (author: ryanbr): make the involuntary-reconnect timer CANCELLABLE so a stale backoff
    // reconnect can't fire after the link is already back and tear down the live connection.
    /** The pending involuntary-reconnect timer, if one is scheduled. Held as a field (NOT an inline
     *  lambda) so a real (re)connect or an explicit user Connect can CANCEL it, and so its body can
     *  no-op if we're already back — otherwise a stale backoff reconnect fires AFTER the link returns
     *  and tears the live connection down (reset+close) or starts a redundant scan. iOS gets this free:
     *  its connectCore() early-returns on an already-connected peripheral; this ports that guard. */
    @Volatile
    internal var pendingReconnectRunnable: Runnable? = null

    /** Bonded-handshake watchdog (#50): every other connect phase has a timeout (scan; MTU settle delay;
     *  keep-alive) but the post-discovery bond/CCCD handshake had none — so a WHOOP 4.0 that wedges
     *  in "finishing secure handshake" (OnePlus Nord 2, #50) never bounced, and keep-alive recovery
     *  bails before [didBond]. This bonded-INDEPENDENT watchdog bounces the link if no genuine bond
     *  lands within its window, mirroring the MTU settle delay. #971: the window ESCALATES per consecutive
     *  bounce ([bondWatchdogBackoff]) so a slow-but-healthy bond gets more time, and after a capped number
     *  of bounces we stop bouncing (see [onBondWatchdog]). Armed when service discovery starts; cancelled
     *  on bond and in reset/teardown. */
    internal val bondWatchdogRunnable = Runnable { a.onBondWatchdog() }

    /** Address of the last strap that reached a GENUINE encrypted bond this run — the live working strap
     *  the registry pin should point at if the pinned one keeps refusing. Null until anything bonds.
     *  @Volatile: written from the GATT bond callback (binder-pool thread on API 26/27). */
    @Volatile
    internal var lastBondedAddress: String? = null

    /** Consecutive INSUFFICIENT_AUTH/ENCRYPTION bond refusals on the CURRENTLY PINNED strap. A stale pin
     *  (pointing at a strap bonded elsewhere / not really here) makes [connect] drop the strap that DOES
     *  bond and loop on the dead pin. Counted here; cleared by any genuine bond. @Volatile — same thread
     *  rationale as above. */
    @Volatile
    internal var pinnedBondRefusals = 0

    /** Consecutive WHOOP 5/MG encrypted-bond refusals this session, with NO genuine bond reached yet.
     *  Distinct from [pinnedBondRefusals] (which is about a stale multi-WHOOP registry pin): this one
     *  drives the user-facing pairing hint (#78). A 5/MG that's still bonded to the official WHOOP app
     *  keeps refusing the just-works bond, so after two refusals we surface concrete pairing-mode
     *  guidance. Reset to 0 on a genuine bond and on a fresh user-initiated connect. @Volatile — written
     *  from the GATT bond callback (binder-pool thread on API 26/27). */
    @Volatile
    internal var bondRefusalStreak = 0

    /** #747 / #750: after the bond is refused persistently, pause auto-reconnect (stop hammering) and write
     *  a one-line epitaph. Fed by the SAME refusal events as [bondRefusalStreak]; its higher give-up
     *  threshold fires once the pairing hint has had several cycles to be acted on. Reset on a genuine bond
     *  or an explicit user reconnect. Twin of iOS `BLEManager.bondGiveUp`. */
    internal val bondGiveUp = BondRefusalGiveUp()

    /** True while auto-reconnect is PAUSED by the #747 give-up. handleDisconnect consults this and skips
     *  scheduling a reconnect; a manual connect()/disconnect() clears it via [bondGiveUp].reset(). @Volatile
     *  because it's written from the GATT bond callback and read on the reconnect path. Twin of iOS
     *  `autoReconnectPausedForBondLoop`. */
    @Volatile
    internal var autoReconnectPausedForBondLoop = false

    /** Guards the once-per-connect service-discovery kick. AtomicBoolean (not @Volatile): callbacks can
     *  land on binder-pool threads on API 26/27, so a stale timer and teardown can race. */
    internal val serviceDiscoveryKicked = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Named so reset can cancel it; an anonymous delayed kick can otherwise act on a later GATT. */
    @Volatile internal var serviceDiscoveryRunnable: Runnable? = null

    /** Last MTU value reported by onMtuChanged and its elapsed realtime, to dedupe a
     *  spurious double callback. The OnePlus Nord 2 BT stack fires onMtuChanged TWICE in quick
     *  succession with the SAME mtu/status (#50). Before discovery was decoupled from this callback,
     *  the duplicate could re-enter discovery and leave every later CCCD write BUSY. Keep the dedup for
     *  stable telemetry and to avoid repeating any future callback-side work. */
    internal var lastMtuValue = -1

    internal var lastMtuAtMs = 0L

    /** Elapsed realtime of the explicit request, for per-link MTU telemetry. */
    @Volatile internal var mtuRequestedAtMs = 0L

    internal var discoveryRetried = false

    internal var platformGatt: (BluetoothDevice, Boolean) -> BluetoothGatt? = a::connectPlatformGatt
}

/**
 * Fail-safe for a producer left armed by a crash, another client, or a lost stop write.
 *
 * A live MG ECG record is EXEMPT (#2846). Type 43 is `REALTIME_RAW_DATA`, which is also the type an
 * MG emits during an ECG capture: an R17 record is type 43, revision 17. Nothing else in this guard
 * knows a capture exists, so before the exemption the fail-safe fired every 30 s for as long as
 * generation ran, which was measured as 49 unrequested `STOP_RAW_DATA` + `TOGGLE_IMU_MODE` pairs in
 * one 25-minute session (#891). The recording survived it; the app was still telling the strap to
 * stop a producer it had started itself.
 *
 * The exemption keys on the FRAME, not on probe state, and that is the load-bearing choice. Neither
 * flag describes generation's lifetime: [ecgProbeListening] covers the 60 s listen window and
 * [ecgProbeArmed] only a send burst, while generation runs to the strap's own 10-minute limit, so a
 * state-keyed carve-out would go quiet for a minute and then resume writing into the rest of the
 * recording. [ecgMayBeRunning] does outlive the window, and is the worse choice for the opposite
 * reason: it stays latched until a completed stop, so keying on it would disarm the fail-safe for
 * exactly the abandoned sessions it exists to recover. Per-frame keeps that recovery intact, because
 * an orphaned IMU producer streaming alongside a capture emits frames that do not decode as R17.
 *
 * [Whoop5Ecg.r17FromFrame] is the same predicate [noteEcgProbeCandidate] counts a packet with, so the
 * probe and this guard cannot disagree about whether a frame is ECG. It is checked last because it is
 * the only test that walks the body: the state and rate-limit checks short-circuit ahead of it.
 *
 * A verified IMU-shaped frame can wake the selected producer's durable Stop retry.
 * Without that record the client sends nothing.
 */
internal fun WhoopClientAssembly.stopUnexpectedRealtimeImu(frame: ByteArray, replayedOffload: Boolean) {
    if (link.connectedFamily != DeviceFamily.WHOOP5 || replayedOffload || !Whoop5RawImu.hasShape(frame)) return
    val type = frame[8].toInt() and 0xFF
    if (type != 43 && type != 51) return
    if (capture.imuSession.pendingOwner != deviceId) return
    if (Whoop5Ecg.r17FromFrame(frame) != null) return
    val now = diagnostics.diagnosticElapsedClock()
    if (now - capture.unexpectedImuStopAtMs < 30_000L) return
    capture.unexpectedImuStopAtMs = now
    replayPendingImuStopIfReady()
    log("Raw IMU fail-safe: checked authenticated pending Stop")
}

internal fun WhoopClientAssembly.captureReceiptOwner() = StrapNativeSession.captureReceiptOwner { deviceId }

internal fun WhoopClientAssembly.setUnbondedProbeSilentLinks(value: Int) {
    runCatching { PuffinExperiment.from(context).setUnbondedProbeSilentLinks(link.lastDeviceAddress, value) }
}

internal fun WhoopClientAssembly.setUnbondedProbeInconclusiveLinks(value: Int) {
    runCatching { PuffinExperiment.from(context).setUnbondedProbeInconclusiveLinks(link.lastDeviceAddress, value) }
}

/** #1804: charge the inconclusive budget for a local teardown. A genuine answer clears it
 *  (alongside the silence budget), because whatever the quiet links were, they were not this
 *  strap declining to talk. */
internal fun WhoopClientAssembly.chargeUnbondedProbeInconclusive() {
    val spent = link.unbondedProbeInconclusiveLinks + 1
    setUnbondedProbeInconclusiveLinks(spent)
    log("Unbonded offload probe: inconclusive link budget now $spent/$UNBONDED_PROBE_MAX_INCONCLUSIVE_LINKS" +
        " (local teardowns are not strap verdicts, but the probe must still terminate (#1804)).")
}

/** The run so far. Guarded: a prefs failure must never break a connect, and 0 reads as "no run", which
 *  is the safe direction - it under-states rather than inventing a history. */
internal fun WhoopClientAssembly.helloDeferredRun(): Int =
    runCatching { NoopPrefs.of(context).getInt(link.helloDeferredKey, 0) }.getOrDefault(0)

internal fun WhoopClientAssembly.setHelloDeferredRun(value: Int) {
    runCatching { NoopPrefs.of(context).edit().putInt(link.helloDeferredKey, value).apply() }
}

internal fun WhoopClientAssembly.linkEvent(event: LinkInput): Boolean {
    val prevDown = linkController.snapshot.isDown
    val entry = linkController.dispatch(event)
    val n = entry.snapshot
    if (n.isDown && !prevDown && link.gatt != null) revokeGattAdmission()
    link.autoReconnectPausedForBondLoop = n.pauseAt != null
    if (entry.accepted && (event is LinkInput.HandshakeReady || event is LinkInput.EncryptedResult ||
            event is LinkInput.OsBondState || n.isDown || n.isConnecting)) {
        link.didBond = n.protocolAcknowledged
        link.connectHandshakeDone = n.handshakeReady
        val secure = n.osBonded && n.encryptedOk
        projection._state.update {
            it.copy(
                linkState = n.stateLabel,
                historyReady = n.handshakeReady,
                encryptedBond = secure,
                bonded = secure,
            )
        }
    } else {
        projection._state.update { if (it.linkState == n.stateLabel) it else it.copy(linkState = n.stateLabel) }
    }
    if (entry.accepted) {
        when (event) {
            is LinkInput.DataStalled -> diagnostics.activeLinkSession?.recordGap(1)
            is LinkInput.BondRequested -> diagnostics.activeLinkSession?.setBondState("BOND_BONDING")
            is LinkInput.BondRefused -> {
                diagnostics.activeLinkSession?.setBondState("BOND_REFUSED")
                diagnostics.activeLinkSession?.setBondRefusal(com.noop.ble.ledger.LinkIdentity.BOND_REFUSAL_SMP_AUTH)
            }
            else -> Unit
        }
    }
    link.linkTransitionObserver?.invoke(entry)
    return entry.accepted
}

internal fun WhoopClientAssembly.currentLinkState(): LinkSnapshot = linkController.snapshot

internal fun WhoopClientAssembly.linkLedger(): List<LinkTransitionResult> = linkController.ledger()

internal fun WhoopClientAssembly.linkStateNow(): LinkSnapshot = linkController.snapshot

/** A connect attempt begins: close out whatever the machine still holds, then scan and connect. */
internal fun WhoopClientAssembly.linkConnecting(standing: Boolean): Boolean {
    val s = linkStateNow()
    if (!s.isDown && !s.isScanning) linkEvent(LinkInput.Disconnected("superseded"))
    return linkEvent(if (linkController.snapshot.isScanning) LinkInput.ConnectRequested else LinkInput.DirectConnect(standing))
}

/** Data arrived: only meaningful once bonded-encrypted, so the ledger is not filled with refusals. */
internal fun WhoopClientAssembly.linkDataFlowing() {
    val s = linkStateNow()
    if (s.isBondedEncrypted || s.isDegraded) linkEvent(LinkInput.DataFlowing)
}

/** #1635: record an OS bond-state transition in the strap log. The OS pairing flow has never been
 *  observed, which is what leaves the 5/MG bond failure undecided - see [bondStateTraceLine]. */
internal fun WhoopClientAssembly.onBondStateChanged(previous: Int, current: Int, address: String?, reason: Int? = null) {
    if (dispatchGattCallback { onBondStateChanged(previous, current, address, reason) }) return
    if (address != null && address.equals(link.lastDeviceAddress, ignoreCase = true)) {
        if (previous == BluetoothDevice.BOND_BONDING &&
            current == BluetoothDevice.BOND_NONE &&
            linkController.snapshot.isBonding
        ) {
            if (linkEvent(LinkInput.BondRefused)) link.gatt?.let { handle ->
                safeGatt("disconnect refused bond") { handle.disconnect(); true }
            }
        } else {
            linkEvent(LinkInput.OsBondState(current == BluetoothDevice.BOND_BONDED))
            diagnostics.activeLinkSession?.setBondState(bondStateName(current))
        }
    }
    // Time against whichever request is actually outstanding. The hello takes precedence when both
    // are, but the explicit-pairing experiment deliberately sends no hello, so without the second
    // marker every transition it causes would print untimed — and how long a pairing took is most of
    // what makes it diagnosable (#1635).
    val helloMs = link.msSinceClientHello
    val bondMs = link.explicitBondRequestedAtMs
        .takeIf { it > 0L }?.let { diagnostics.diagnosticElapsedClock() - it }
    val since = helloMs ?: bondMs
    val label = if (helloMs != null) "CLIENT_HELLO" else "the pairing request"
    if (!shouldTraceBondState(address, link.lastDeviceAddress, since != null)) return
    link.sawBondTransitionThisLink = true
    log(bondStateTraceLine(previous, current, address, since, label, reason))
}

internal fun WhoopClientAssembly.onOptionalOperationTimeout(
    handle: BluetoothGatt,
    generation: Int,
    kind: GattOpKind,
) {
    if (isCurrentLink(handle, generation)) {
        log("${kind.name} timed out — releasing GATT queue slot without retiring link")
    }
}

internal fun WhoopClientAssembly.onOperationTimeout(handle: BluetoothGatt, generation: Int) {
    if (isCurrentLink(handle, generation)) {
        val operationsKind = checkNotNull(operations.activeKind)
        if (operationsKind == GattOpKind.BATTERY || operationsKind == GattOpKind.RSSI) {
            log("${operationsKind.name} timed out — releasing GATT queue slot without retiring link")
            return
        }
        if (operationsKind == GattOpKind.DISCOVERY || operationsKind == GattOpKind.MTU) {
            retireFailedSetup(operationsKind.name)
        } else {
            retireTimedOutOperation(operationsKind.name)
        }
    }
}

/**
 * USER-initiated connect (the Connect button, the scan flow, Add-a-WHOOP). Begin scanning for the
 * WHOOP custom service, then connect to the first match.
 * Port of `BLEManager.connect()` → `central.scanForPeripherals(withServices:[customService])`.
 *
 * The ONLY entry that grants the #1635 one-shot handshake retry. System-initiated paths — the
 * radio-on rescan, the bond-loop salvage probe, both deferred reconnect timers — MUST use
 * [connectFromSystem]. Field log 260901-1022: the stale-OS-bond fallback routed a SCAN-driven
 * reconnect through here, so a suppressed strap wrote a second unanswered hello and paid a second
 * ~4.8s drop that no user had asked for. Apple has kept these two entries apart since #78 hole-2.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connect(model: WhoopModel = WhoopModel.WHOOP4) = connectInternal(model, userInitiated = true)

/**
 * SYSTEM-initiated connect: identical to [connect] except it never grants the handshake retry.
 *
 * A timer firing is not the user saying "try again". Suppression exists precisely so the automatic
 * reconnects behind a failed attempt stop writing the hello; handing them the retry re-opens the loop
 * one link at a time, and does it invisibly, because every line it produces looks exactly like the
 * user having tapped Connect. Kotlin twin of `BLEManager.connectFromSystem`.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectFromSystem(model: WhoopModel = WhoopModel.WHOOP4) = connectInternal(model, userInitiated = false)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectInternal(model: WhoopModel, userInitiated: Boolean) {
    if (disposed) return
    if (userInitiated) StrapResume.ownerAction(context, stopped = false)
    if (dispatchGattCallback { connectInternal(model, userInitiated) }) return
    if (disposed) return
    val target = target.whoopTarget
    // #1881: only the SYSTEM path is gated. This class already draws that line — `connect()` is the
    // user's explicit Connect button, `connectFromSystem()` is every automatic path — and the report's
    // complaint is only ever about NOOP acting on its own. Gating both would have made the Connect
    // button silently dead while DevicesScreen showed a "Reconnecting…" toast.
    if (!userInitiated && (commands.handshakeRecoveryAttempts >= 3 || StrapResume.ownerStopped(context) || !whoopConnectAllowed("connect-from-system"))) return
    link.intentionalDisconnect = false
    // #1635: an explicit Connect is the user saying "try the handshake again" — the documented way out
    // of hello suppression, and the reason suppression is never a permanent verdict. Consumed by the
    // first connect that reaches the hello decision, so it is granted here and nowhere else.
    if (userInitiated) {
        link.helloRetryRequested = true
        commands.handshakeRecoveryAttempts = 0
    }
    // PR #588: an explicit user-driven Connect is never an out-of-range retry — clear the involuntary-
    // reconnect streak so this scan (and any reconnects it spawns) starts back at the snappy
    // LOW_LATENCY scan mode + the 3s backoff base, never inheriting a backed-off lower-power scan.
    resetReconnectBackoff()
    // #1030 (ryanbr): an explicit user Connect supersedes any pending involuntary reconnect timer.
    cancelPendingReconnect()
    link.selectedModel = model
    val adp = link.adapter
    // No Bluetooth LE hardware at all (most often an emulator / virtual device).
    if (adp == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
        log("No Bluetooth LE on this device")
        projection._state.update { it.copy(
            scanning = false,
            statusNote = "This device has no Bluetooth LE. NOOP has to run on a real phone with " +
                "Bluetooth, near your strap. It can't connect from an emulator or virtual device.") }
        return
    }
    if (!adp.isEnabled) {
        log("Bluetooth is off")
        projection._state.update { it.copy(
            scanning = false, statusNote = "Bluetooth is off. Turn it on, then tap Connect.") }
        return
    }
    val sc = link.scanner
    if (sc == null) {
        log("No BLE scanner available")
        projection._state.update { it.copy(statusNote = "Bluetooth isn't ready yet. Try again in a moment.") }
        return
    }
    if (link.scanning) {
        log("Scan already in progress — ignoring")
        return
    }
    // #1635: we may already HOLD a working link, and a Connect tap must not tear it down to rebuild
    // it. This used to sit inside the direct-attach branch, which only ran for a strap the OS had
    // bonded — so once that branch answered for the pinned strap alone, an install with no pin lost
    // the guard entirely and a tap on a live, bonded, streaming link rebuilt it. The question is
    // about the link in hand, not about the pin, so it is asked here.
    link.gatt?.device?.let { held ->
        val silent = diagnostics.diagnosticElapsedClock() - livePersistence.lastDataAtMs
        if (connectKeepsExistingLink(genuinelyBonded = link.didBond, connected = projection._state.value.connected,
                                     sameDevice = true, silentMs = silent,
                                     stallFuseMs = liveLinkStallFuseMs())) {
            link.helloRetryRequested = false
            log("Connect: already connected and bonded to ${held.name ?: "WHOOP"}, last data" +
                    " ${silent / 1000}s ago — keeping the link rather than rebuilding it (#1635).")
            return
        }
    }
    // Reach the strap this install NAMES without a scan. Prefer a band the OS already holds connected
    // (getConnectedDevices returns it even after it stops advertising), then a bonded band that is not
    // currently connected (a direct connect avoids the status=133 first-operation failure seen on
    // scan-based 5/MG reconnects). Both helpers answer only for the pinned address now, so an install
    // that names no strap falls through to the scan, where `StrapClaim` decides. A stale connection or
    // bond falls back to a scan via handleDisconnect.
    //
    // The family comes from that strap's registry row (`DeviceFamily.forRegistryModel`, the one
    // canonical resolver), not from a constant: this path used to frame every direct attach as a 5/MG
    // and announce it as one, which is how a log read "Connecting to your WHOOP 5.0 / MG…" while the
    // strap in question was somebody else's. The row read is a suspend call, so the decision hops to
    // the IO scope and comes back to the main looper, as the scan's own claim read does.
    val direct = getConnectedWhoopDevice() ?: bondedWhoopDevice()
    if (direct != null) {
        lookupDirectAttachModel(direct, userInitiated, target)
        return
    }
    link.userRequestedScan = userInitiated
    startScan(model, allowFallback = true)
}

internal fun WhoopClientAssembly.lookupDirectAttachModel(
    direct: BluetoothDevice, userInitiated: Boolean, expected: WhoopTarget,
) = synchronized(target.whoopTargetLock) {
    if (target.whoopTarget !== expected) return
    target.directAttachLookup?.cancel()
    val lookupToken = ++target.connectAttemptGeneration
    target.activeDirectAttachLookupToken = lookupToken
    target.directAttachLookup = ioScope.launch {
        val row = runCatching {
            repository.pairedDevices().firstOrNull { it.peripheralId.equals(direct.address, true) }
        }.getOrNull()
        if (!isActive) return@launch
        val family = com.noop.protocol.DeviceFamily.forRegistryModel(row?.model)
        val resolved = if (family == com.noop.protocol.DeviceFamily.WHOOP4) WhoopModel.WHOOP4
                       else WhoopModel.WHOOP5_MG
        handler.post { attachDirectly(direct, resolved, userInitiated, expected, lookupToken) }
    }
}

/**
 * Attach to [direct], the strap this install names, without scanning. [resolved] is its family as its
 * registry row gives it, so the pipeline is framed and the wearer is told the truth about which strap
 * is being reached.
 */
internal fun WhoopClientAssembly.attachDirectly(
    direct: BluetoothDevice, resolved: WhoopModel, userInitiated: Boolean, target: WhoopTarget, lookupToken: Long,
) {
    if (!mayOpen(target, lookupToken)) return
    // The family the strap's registry row gives it, so the pipeline is framed for the strap actually
    // being reached. A stale selection is corrected here, which is why this is set before the connect
    // rather than left to the scan that no longer runs.
    link.selectedModel = resolved
    // Keeping an already-working link is decided in `connect` now, before this path is chosen at all:
    // that question is about the link in hand and not about which strap we are reaching for (#1635).
    log("Easy-connect: attaching directly to ${direct.name ?: "WHOOP"} (no scan needed)")
    projection._state.update { it.copy(
        scanning = false, whoop5Detected = false,
        statusNote = "Connecting to your ${resolved.displayName}…",
    ) }
    if (openGatt(direct, autoConnect = false, alreadyAuthorised = userInitiated, expected = target, lookupToken = lookupToken)) {
        link.intentionalDisconnect = false
        link.bondedDirectAttempt = true
    }
}

/**
 * Start a service-filtered scan for [model], re-framing for its family so a fallback rotation
 * decodes the strap it actually finds. When [allowFallback] is true, schedule a one-shot rotation
 * to the other WHOOP family after [SCAN_FALLBACK_DELAY_MS] of no discovery — recovers reconnect
 * when the persisted preference is stale after an update/restore. Discovery/connect cancels both
 * the fallback and the not-found timeout. Port of macOS BLEManager.startScan(for:allowFallback:).
 */
@SuppressLint("MissingPermission")
/**
 * No gate here, deliberately: the only callers are [connectInternal] — which gates the system path —
 * and this method's own family-rotation timeout, which cannot start a scan that one of those did not.
 * Gating here as well would block the user's explicit Connect.
 */
internal fun WhoopClientAssembly.startScan(model: WhoopModel, allowFallback: Boolean) {
    if (disposed) return
    if (dispatchGattCallback { startScan(model, allowFallback) }) return
    if (!linkController.snapshot.isScanning && !linkEvent(LinkInput.ScanStarted)) return
    synchronized(target.whoopTargetLock) { target.connectAttemptGeneration++ }
    link.connectScanDeadlineMs = SystemClock.elapsedRealtime() + SCAN_TIMEOUT_MS
    handler.removeCallbacks(link.scanTimeoutRunnable)
    handler.postDelayed(link.scanTimeoutRunnable, SCAN_TIMEOUT_MS)
    scanFamily(model, allowFallback)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.scanFamily(model: WhoopModel, allowFallback: Boolean) {
    if (!linkController.snapshot.isScanning) return
    // #1635: one advertisement line per SCAN, not per process. The question this answers is whether
    // a strap advertises differently in pairing mode, which is only visible by comparing a scan
    // before it was put into pairing mode against one after — so the latch has to reopen here.
    link.advertisementLogged = false
    handler.removeCallbacks(link.scanFallbackRunnable)
    stopScan()
    // Defensive: the normal auto-connect scan is NEVER a present-scan. Clearing the flag here means a
    // leaked wizard present-scan (e.g. the wizard was dismissed without stopWhoopScan) can't divert
    // this connect's onScanResult into accumulate-not-connect. No-op on the (default) single-WHOOP path.
    probes.scanningForList = false
    link.selectedModel = model
    val sc = link.scanner ?: run {
        log("No BLE scanner available")
        projection._state.update { it.copy(scanning = false, statusNote = "Bluetooth isn't ready yet. Try again in a moment.") }
        return
    }
    // Filter to the strap we're targeting plus diagnostic-only WHOOP service families. The callback
    // explicitly refuses unsupported families before any persist/connect path, so this broadens
    // visibility without routing unknown framing into GATT.
    val filters = (listOf(model.service.toString()) + WhoopGattServiceFamily.unsupportedServiceUuidStrings)
        .distinct()
        .map { uuid ->
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(uuid))).build()
        }
    // LOW_LATENCY for a snappy first connect, mirroring the desktop app's eager scan — but PR #588:
    // a SUSTAINED involuntary-reconnect streak ([failedReconnectAttempts] past the threshold) drops to
    // the lower-power BALANCED mode so an out-of-range strap stops pinning the radio at full power. A
    // user Connect resets the streak to 0, so a manual reconnect always scans at LOW_LATENCY.
    // We do NOT allow duplicates (CBCentralManagerScanOptionAllowDuplicatesKey: false).
    val scanMode = scanModeForReconnectAttempts(link.failedReconnectAttempts)
    if (scanMode != ScanSettings.SCAN_MODE_LOW_LATENCY) {
        log("Scan: backing off to lower-power mode after ${link.failedReconnectAttempts} involuntary reconnects (PR #588)")
    }
    val settings = ScanSettings.Builder()
        .setScanMode(scanMode)
        .build()
    log("Scanning for ${model.displayName}…")
    link.scanning = true
    projection._state.update { it.copy(scanning = true, whoop5Detected = false, statusNote = "Searching for your ${model.displayName}…") }
    val scanTarget = target.whoopTarget
    val deadlineMs = link.connectScanDeadlineMs
    scanOwner.start(
        deadlineMs = deadlineMs,
        allowed = {
            link.scanning && target.whoopTarget === scanTarget && context.hasDeferredScanPermission() &&
                link.adapter?.isEnabled == true && !probes.scanningForList && !link.intentionalDisconnect &&
                (link.userRequestedScan || whoopConnectAllowed("deferred-scan"))
        },
        denied = {
            if (SystemClock.elapsedRealtime() >= deadlineMs) link.scanTimeoutRunnable.run() else stopScan()
        },
    ) {
        try {
            val callback = newScanCallback()
            link.activeScan = callback
            link.scanCleanup += callback
            sc.startScan(filters, settings, callback)
        } catch (se: SecurityException) {
            link.activeScan = null
            // Android 12+: BLUETOOTH_SCAN/CONNECT not granted. This is the #1 reason connect fails.
            link.scanning = false
            log("Scan blocked (permission): ${se.message}")
            projection._state.update { it.copy(
                scanning = false,
                statusNote = "NOOP needs the Nearby devices / Bluetooth permission. Allow it in " +
                    "Settings → Apps → NOOP → Permissions, then tap Connect.") }
            return@start
        } catch (t: Throwable) {
            link.activeScan = null
            link.scanning = false
            log("Scan failed to start: ${t.message}")
            projection._state.update { it.copy(scanning = false, statusNote = "Couldn't start scanning: ${t.message}") }
            return@start
        }
        // Before the hard timeout, try the other family once in case the family preference is stale.
        if (allowFallback) {
            handler.postDelayed(link.scanFallbackRunnable, SCAN_FALLBACK_DELAY_MS)
        }
    }
}

/**
 * Intentionally tear down the link and stop scanning.
 * Port of `BLEManager.disconnect()` (sets intentionalDisconnect, cancels the connection).
 */
internal fun WhoopClientAssembly.disconnect() {
    StrapResume.ownerAction(context, stopped = true)
    disconnectSelectedLink()
}

internal fun WhoopClientAssembly.disconnectSelectedLink() {
    val request = synchronized(target.whoopTargetLock) {
        noteLocalTeardown("userDisconnect")   // #1020
        invalidateSerialLink()
        DisconnectRequest(link.gatt, target.activeDirectAttachLookupToken).also { link.requestedDisconnect = it }
    }
    if (dispatchGattCallback { disconnectOnGattHandler(request) }) return
    disconnectOnGattHandler(request)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.disconnectOnGattHandler(request: DisconnectRequest) {
    if (link.gatt != null && link.gatt !== request.gatt) return
    history.capturePriority.clear()
    link.intentionalDisconnect = true
    if (history.backfilling) {
        sendBestEffortAbortHistorical("disconnect")
        history.backfiller.linkEnded()
        exitBackfilling("disconnect")
    } else {
        bumpOffloadGeneration()
        completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    }
    handler.removeCallbacks(link.scanTimeoutRunnable)
    // #1030 (ryanbr): a user teardown supersedes any pending involuntary reconnect timer.
    cancelPendingReconnect()
    stopScan()
    disarmWriteGate()
    if (!linkController.snapshot.isDown) linkEvent(LinkInput.Disconnected("intentional"))
    // A user-initiated teardown is a clean slate: clear the #617 bond-loop streak so the next (manual)
    // reconnect starts fresh rather than inheriting old suspicion. Twin of macOS disconnect().
    history.postBondLoop.reset()
    // #747/#750: a clean teardown clears the bond-refusal give-up + un-pauses auto-reconnect.
    link.bondGiveUp.reset()
    // #971: a clean teardown also clears the bond-watchdog bounce streak (fresh escalation next time).
    linkController.resetBondWatchdog()
    // A clean teardown clears the status-147 establishment-timeout streak too (same clean-slate rule).
    history.establishTimeout.reset()
    if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
    // #711: a user-initiated teardown resolves the re-pair guide (no longer looping).
    projection._state.update { it.copy(scanning = false, statusNote = null, reconnectGuide = null) }
    // disconnect() can throw on a dead binder (radio off, #314). Also, a pending autoConnect=true
    // GATT that has not reached STATE_CONNECTED yet often never delivers onConnectionStateChange,
    // leaving the OS holding an active GATT client unless close() runs immediately.
    val wasConnected = projection._state.value.connected
    try {
        link.gatt?.disconnect()   // onConnectionStateChange(DISCONNECTED) does the teardown + close when connected.
    } catch (t: Throwable) {
        log("gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down directly")
        teardownAfterGattFailure()
        return
    }
    if (!wasConnected && link.gatt != null) {
        teardownAfterGattFailure()
    }
}

/** Radio loss may omit DISCONNECTED. The application observer retires the handle and cancels reconnects. */
internal fun WhoopClientAssembly.onBluetoothRadioOff() {
    synchronized(target.whoopTargetLock) {
        link.closingGatt = link.gatt
        invalidateSerialLink()
    }
    handler.post {
        // Always cancel queued scans, timeouts, and reconnect backoff even if no GATT is open yet,
        // so nothing keeps poking the Bluetooth stack while the user turns Bluetooth off.
        handler.removeCallbacks(link.scanTimeoutRunnable)
        cancelPendingReconnect()
        runCatching { stopScan() }
        disarmWriteGate()
        if (!linkController.snapshot.isDown) linkEvent(LinkInput.Disconnected("bluetooth-off"))
        link.intentionalDisconnect = true
        if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
        if (link.gatt != null || projection._state.value.connected) {
            log("Bluetooth radio turned off — tearing down the orphaned link (#314)")
            runCatching { link.gatt?.disconnect() }
            teardownAfterGattFailure()
        } else {
            log("Bluetooth radio off — cleared pending scan/reconnect")
        }
        // teardownAfterGattFailure → handleDisconnect already publishes connected=false; make the
        // "off" reason explicit for the UI so it reads "Bluetooth is off" rather than "Reconnecting…".
        projection._state.update { it.copy(
            connected = false, scanning = false, streamingLiveHR = false,   // #56: keep streamingLiveHR ⟹ connected
            statusNote = "Bluetooth is off.",
        ) }
    }
}

/**
 * wo-cdm (#106): system reports an associated strap in BLE range. Strictly guarded input to
 * the existing reconnect path: never overrides [intentionalDisconnect], bond-loop pause,
 * non-WHOOP active source, wrong [preferredAddress] pin, or an already-live link; never resets
 * [failedReconnectAttempts] or [helloRetryRequested] and never writes any new BLE command.
 */
internal fun WhoopClientAssembly.onCompanionAppeared(
    address: String,
    model: WhoopModel,
    stillAllowed: () -> Boolean,
    onAttemptStarted: () -> Unit = {},
) {
    // T2-3: fast-path exit before posting to goose-ble-gatt when already connected.
    if (projection._state.value.connected) return
    handler.post {
        if (StrapResume.ownerStopped(context) || !whoopConnectAllowed("companion-presence")) return@post
        if (link.gatt != null || projection._state.value.connected || projection._state.value.scanning) return@post
        if (link.intentionalDisconnect || link.autoReconnectPausedForBondLoop) return@post
        val targetAddr = com.noop.ble.companion.CompanionBackends.normalizedAddress(address) ?: return@post
        val pin = target.preferredAddress
        if (pin != null && !targetAddr.equals(pin, ignoreCase = true)) return@post
        if (!stillAllowed() || !com.noop.ble.companion.CompanionBackends.isBonded(context, targetAddr)) return@post
        // Permissions can disappear between bond verification and connectGatt.
        runCatching { reconnectToAddress(targetAddr, model) }.onFailure {
            log("Companion: reconnect failed")
        }
        if (link.gatt != null) {
            log("Companion: appeared — reconnecting")
            onAttemptStarted()
        }
    }
}

/** Foreground probes share the reducer’s monotonic floor with standing connects. */
internal fun WhoopClientAssembly.salvageProbeIfBondLoopPaused() {
    handler.post {
        if (link.intentionalDisconnect || link.gatt != null || link.scanning || !link.autoReconnectPausedForBondLoop) return@post
        if (!linkEvent(LinkInput.Probe(diagnostics.diagnosticElapsedClock(), standing = false))) return@post
        log("Bond-loop pause: one salvage probe (the strap may have been freed since the give-up) - the give-up stays latched")
        link.intentionalDisconnect = false
        val dev = link.lastDevice
        if (dev != null && isPreferred(dev)) connectToDevice(dev, autoConnect = true)
        else connectFromSystem(link.selectedModel)
    }
}

/** Park one passive connection to the preferred device while pairing is paused. */
internal fun WhoopClientAssembly.standingConnectWhilePausedIfDue() {
    handler.post {
        if (link.intentionalDisconnect || link.gatt != null || link.scanning || !link.autoReconnectPausedForBondLoop) return@post
        val dev = link.lastDevice ?: return@post
        if (commands.handshakeRecoveryAttempts >= 3 || !isPreferred(dev) || !linkEvent(LinkInput.Probe(diagnostics.diagnosticElapsedClock(), standing = true))) return@post
        log("Bond-loop pause: parking a standing connect so the strap is claimed the moment it is reachable (#1539) - the give-up stays latched")
        link.intentionalDisconnect = false
        connectToDevice(dev, autoConnect = true)
    }
}

/**
 * Switch which strap we'll connect to next: drop the current strap and clear the **sticky** bond
 * state so a newly-picked model bonds fresh. Without this, `bonded` stayed true from the first strap,
 * which hid the strap picker and kept the scan pointed at the old family's service — so a user with
 * both a WHOOP 4 and a 5/MG couldn't switch between them. Mirrors macOS BLEManager.prepareForModelSwitch.
 */
internal fun WhoopClientAssembly.prepareForModelSwitch() {
    if (dispatchGattCallback { prepareForModelSwitch() }) return
    disconnectSelectedLink()
    link.lastDevice = null   // don't auto-reconnect to the old strap; the next connect scans for the new model
    projection._state.update { it.copy(connected = false, bonded = false, encryptedBond = false, hrLinked = false,
                            streamingLiveHR = false,   // #56: a device switch drops any external stream too
                            r22FlagsAccepted = 0, deepPacketsThisSession = 0) }   // #174 reset per session
}

/**
 * Idle the engine before presenting an Add-a-WHOOP scan - but ONLY when we're not already connected
 * to a strap of this same model. Opening the scan must NOT tear down a live, bonded same-model
 * connection (#74, the Android half of the v5.2.3 iOS fix): [prepareForModelSwitch] dropped the live
 * strap mid-session (killing live HR/haptics/offload), set [intentionalDisconnect] AND nulled
 * [lastDevice], so a wizard dismissed without picking left the strap disconnected FOR GOOD - and a
 * 5/MG re-bond after the teardown refuses with insufficient-auth and loops on "connecting". The
 * keep-path touches NOTHING (not [gatt], not [lastDevice], not [intentionalDisconnect]):
 * [scanForWhoops] only borrows the LE scanner and never disturbs the connection. A genuine model
 * switch (live 4.0 while scanning 5/MG, or nothing connected) still idles via [prepareForModelSwitch]
 * so the scan starts clean. Decision extracted as the pure [shouldKeepLiveConnectionForPresentScan].
 * Kotlin twin of macOS `BLEManager.prepareForPresentScan`.
 */
internal fun WhoopClientAssembly.prepareForPresentScan(model: WhoopModel) {
    if (dispatchGattCallback { prepareForPresentScan(model) }) return
    if (shouldKeepLiveConnectionForPresentScan(projection._state.value.connected, link.selectedModel, model)) {
        log("Add-a-WHOOP scan: keeping the live ${link.selectedModel.displayName} connection (#74) - presenting nearby straps without dropping it")
        return
    }
    prepareForModelSwitch()
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.closeReleased(handle: BluetoothGatt) {
    if (link.releasedHandles.remove(handle)) runCatching { handle.close() }
}

/**
 * H3 (#520): fully RELEASE the strap when the user REMOVES it from the Devices screen, so the band can
 * enter pairing mode. Archiving the registry row alone left NOOP still holding the strap — the
 * disconnect→3s-reconnect timer, the targeted-connect pin, and the persisted last-device address ALL
 * still pointed at it, so it stayed connected and the user could never put it into pairing mode (a
 * connected WHOOP can't show its blue pairing LEDs). This stops auto-reconnect, drops the live link,
 * and clears EVERY reference that points at this strap so NOOP lets go for good — until the user
 * deliberately reconnects (which clears intentionalDisconnect again via connect()). Kotlin twin of iOS
 * `BLEManager.forgetDevice` (which iOS already wires from DevicesView's Remove). Runs on the main looper.
 */
internal fun WhoopClientAssembly.releaseStrap() {
    val request = synchronized(target.whoopTargetLock) {
        noteLocalTeardown("releaseStrap")
        history.capturePriority.clear()
        DisconnectRequest(link.gatt, target.activeDirectAttachLookupToken, releaseGeneration = target.connectAttemptGeneration)
            .also { link.requestedDisconnect = it }
    }
    // #1635: a forgotten strap re-added later deserves a fresh tree dump — its firmware may have
    // changed in between, and that is exactly when a new characteristic would appear.
    link.gattTreeDumpedFor = null
    handler.post {
        // Its own terminal callback may already have closed the handle and queued a reconnect.
        if (target.connectAttemptGeneration != request.releaseGeneration || (link.gatt != null && link.gatt !== request.gatt)) return@post
        cancelPendingReconnect()
        history.capturePriority.clear()
        // Captured before the clearing below nulls `lastDevice`, which `lastDeviceAddress` reads through.
        val releasedAddress = link.lastDeviceAddress
        link.intentionalDisconnect = true     // defuse the disconnect→3s-reconnect loop's guard
        handler.removeCallbacks(link.scanTimeoutRunnable)
        handler.removeCallbacks(link.scanFallbackRunnable)
        stopScan()
        // Clear the targeting that could re-grab this strap: the #52 pin and the remembered last device.
        target.preferredAddress = null          // back to "connect to the first WHOOP found" (single-WHOOP default)
        link.lastDevice = null                // do not automatically reconnect to the released device
        link.pinnedBondRefusals = 0
        // #747/#750 invariant: releasing a strap fully resets the give-up + pause (like disconnect())
        // so a paused state can never outlive the strap it belonged to and wedge a later re-add.
        link.bondRefusalStreak = 0
        link.bondGiveUp.reset()
        // #1635: the hello-suppression latch is exactly that kind of state and, unlike the give-up, it
        // is PERSISTED — so without this it outlives the strap it belonged to, silently suppressing the
        // handshake on a re-add and leaving a stale pref behind for a strap the user removed.
        // Re-latching costs the same five refusals it always did. Twin of the Swift `forgetDevice`.
        runCatching { com.noop.prefs.NoopPrefs.setHelloSuppressed(context, releasedAddress, false) }
        // #1635: clearing the latch means the pairing request is asked again, so its one-shot line has
        // to be able to report the next retirement. Twin of the reset in [clearPairingHint]; without
        // it a re-added strap stops asking with nothing in the log saying why, which is the silent
        // stop this whole area exists to stop repeating.
        link.explicitBondGiveUpLogged = false
        history.establishTimeout.reset()   // a 147 streak belongs to the released strap; never outlives it
        if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
        // Drop the persisted last-device pin so a relaunch / radio-on doesn't auto-reconnect to it (#67).
        NoopPrefs.clearLastDevice(context)
        // Drop the live BLE link so the strap is free to enter pairing mode. disconnect() can throw on a
        // dead binder; tear down directly if so (the #314 path).
        link.gatt?.let { released ->
            val waitForCallback = projection._state.value.connected
            link.releasedHandles += released
            // Retire logical ownership before disconnect can deliver a terminal callback.
            teardownAfterGattFailure()
            val requested = runCatching { released.disconnect() }.isSuccess
            if (waitForCallback && requested) handler.postDelayed({ closeReleased(released) }, 3_000L)
            else closeReleased(released)
        }
        projection._state.update { releasedLiveState(it) }
        log("Device removed — released the strap: stopped auto-reconnect, dropped the link, cleared " +
            "targeting. Put it in pairing mode (blue LEDs) to re-pair if you want it back. (#520)")
    }
}

/** Point live and historical samples at [id] when it agrees with the current selection.
 * A source reconciliation that precedes its identity commit is completed by [commitActiveSelection]. */
internal fun WhoopClientAssembly.setActiveDeviceId(id: String) = setActiveDeviceId(id, StrapNativeSession.activeSelection)

internal fun WhoopClientAssembly.setActiveDeviceId(id: String, selection: StrapActiveSelection) {
    if (id.isEmpty()) return
    val changed = synchronized(target.whoopTargetLock) {
        var changedId = false
        val applied = StrapNativeSession.attributeSource(id, selection) {
            changedId = deviceId != id
            if (target.whoopTarget.id != id) target.whoopTarget = WhoopTarget(null, target.whoopTarget.address)
            publishSampleIds(id)
        }
        if (!applied) return
        changedId
    }
    sampleSourceSelected(changed)
}

/** Reconciliation can select the connected target before the application commits its new registry id. */
internal fun WhoopClientAssembly.commitActiveSelection(id: String, isWhoop: Boolean?) {
    synchronized(target.whoopTargetLock) {
        val repoint = isWhoop ?: (target.whoopTarget.id == id)
        StrapNativeSession.followActive(id) {
            if (repoint) publishCommittedSampleIds(id) else projection.operationalSelection.value = StrapNativeSession.activeSelection to false
        }
    }
}

/** Called inside CoreShadow publication. Client cleanup runs later on the handler. */
internal fun WhoopClientAssembly.publishCommittedSampleIds(id: String) {
    val changed = deviceId != id
    publishSampleIds(id)
    val epoch = StrapNativeSession.activeSelection
    projection.operationalSelection.value = epoch to capture.activeDeviceIsWhoop
    handler.post { if (deviceId == id && StrapNativeSession.activeSelection === epoch) applySampleSelection(id, changed) }
}

internal fun WhoopClientAssembly.revokeGattAdmission() {
    deviceCommands.revokedGatt = link.gatt
    handler.removeCallbacks(link.closeRevokedLink)
    handler.postDelayed(link.closeRevokedLink, 3_000L)
    link.gattOps = null
    operations.reset()
    cancelLinkRunnables()
    invalidatePendingRetryTimer()
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    cancelBondWatchdog()
}

internal fun WhoopClientAssembly.cancelLinkRunnables() {
    deviceCommands.linkScopedRunnables.forEach(handler::removeCallbacks)
    deviceCommands.linkScopedRunnables.clear()
}

internal fun WhoopClientAssembly.runOnThisLink(delayMs: Long, action: (BluetoothGatt) -> Unit) {
    val scheduledOn = link.gatt ?: return
    val generation = history.connectGeneration
    val runnable = object : Runnable {
        override fun run() {
            deviceCommands.linkScopedRunnables.remove(this)
            if (isCurrentLink(scheduledOn, generation)) action(scheduledOn)
        }
    }
    deviceCommands.linkScopedRunnables.add(runnable)
    handler.postDelayed(runnable, delayMs)
}

internal fun WhoopClientAssembly.isCurrentLink(g: BluetoothGatt, generation: Int): Boolean =
    link.gatt === g && deviceCommands.revokedGatt !== g && history.connectGeneration == generation

/** A callback from a GATT handle that is no longer the link. Said once per handle, then dropped. */
internal fun WhoopClientAssembly.isStaleGatt(g: BluetoothGatt, what: String): Boolean {
    if (g === link.gatt && g !== deviceCommands.revokedGatt) return false
    if (link.staleGattLogged !== g) {
        link.staleGattLogged = g
        log("GATT: ignoring $what from a link that has already ended")
    }
    return true
}

internal inline fun WhoopClientAssembly.dispatchGattCallback(crossinline action: () -> Unit): Boolean {
    if (Looper.myLooper() == handler.looper) return false
    handler.post { action() }
    return true
}

/**
 * The UNBONDED DIS attempt (#1635 follow-up). Deliberately separate from [readDisIdentity], which runs
 * only inside the post-bond handshake and therefore never runs at all on a strap that will not bond.
 */
internal fun WhoopClientAssembly.readDisIdentityUnbonded(g: BluetoothGatt) {
    val refused = runCatching {
        disRefusedPrefKey(g.device.address)?.let {
            context.getSharedPreferences(com.noop.prefs.NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
                .getBoolean(it, false)
        } ?: false
    }.getOrDefault(false)
    if (!shouldReadDisUnbonded(
            isWhoop5 = link.connectedFamily == DeviceFamily.WHOOP5,
            bonded = link.didBond,
            alreadyReadThisLink = history.disRead,
            previouslyRefused = refused,
        )
    ) return
    log("DIS: trying the identity read on an UNbonded link — unproven, and a refusal is itself the" +
        " answer to whether DIS needs an encrypted bond (#490)")
    link.disChainInFlight = readDisIdentity()
}

/**
 * Schedule the unbonded offload probe on a link that will carry NO CLIENT_HELLO (#1635).
 *
 * Called from BOTH no-hello paths for the same reason [scheduleUnbondedDisRead] is: the deferral path
 * returns early, so scheduling it in the suppression path alone would skip exactly the people testing.
 *
 * Staggered AFTER the DIS chain rather than beside it. Both ride one serialized GATT queue, and the DIS
 * reads are the cheaper, already-proven operation — letting four CCCD writes contend with them would
 * make a failure in either unattributable to the one that caused it.
 */
internal fun WhoopClientAssembly.scheduleUnbondedOffloadProbe() {
    handler.removeCallbacks(link.unbondedProbeStartRunnable)
    handler.postDelayed(link.unbondedProbeStartRunnable, BATTERY_ON_CONNECT_DELAY_MS * 4)
}

/**
 * Stage 1: subscribe the puffin notify characteristics on an unbonded link.
 *
 * This is the operation nothing on record has ever completed. The offload arrives on fd4b0003/4/5/7,
 * and those are subscribed in exactly one place — the post-CLIENT_HELLO branch — so a strap that never
 * bonds never has them enabled and could not receive history even if it offered it. See
 * [shouldProbeUnbondedOffload] for why the assumption that they need encryption has never been tested
 * here.
 */
@SuppressLint("MissingPermission")
/** #1867: the latched per-device refusal, read the same way by the probe and by the handshake skip
 *  that serves it — two readers of one fact, so neither can drift from the other. */
internal fun WhoopClientAssembly.unbondedOffloadPreviouslyRefused(address: String?): Boolean = runCatching {
    unbondedOffloadRefusedPrefKey(address)?.let {
        context.getSharedPreferences(com.noop.prefs.NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
            .getBoolean(it, false)
    } ?: false
}.getOrDefault(false)

internal fun WhoopClientAssembly.beginUnbondedOffloadProbe(g: BluetoothGatt) {
    val refused = unbondedOffloadPreviouslyRefused(g.device.address)
    // Read each input ONCE: the gate's verdict and the line that explains it must be about the same
    // state, or the log will name a reason that was not the one that decided.
    val isWhoop5Now = link.connectedFamily == DeviceFamily.WHOOP5
    val optedInNow = PuffinExperiment.from(context).unbondedOffload
    val bondedNow = link.didBond
    val helloWrittenNow = link.helloWrittenThisLink
    val alreadyProbedNow = link.unbondedProbeStartedThisLink
    val silentLinksNow = link.unbondedProbeSilentLinks
    val inconclusiveLinksNow = link.unbondedProbeInconclusiveLinks
    if (!shouldProbeUnbondedOffload(
            isWhoop5 = isWhoop5Now,
            optedIn = optedInNow,
            bonded = bondedNow,
            helloWrittenThisLink = helloWrittenNow,
            alreadyProbedThisLink = alreadyProbedNow,
            previouslyRefused = refused,
            silentLinksSoFar = silentLinksNow,
            inconclusiveLinksSoFar = inconclusiveLinksNow,
        )
    ) {
        // #1949: say WHY, once per link. UNGATED, unlike the pairing dump, and deliberately so: the
        // domain argument to log() is a TAG rather than a gate, so this lands in an ordinary strap
        // log. That is the point — it explains a silence to whoever reads the log they already have,
        // and it costs one line, only on a no-hello 5/MG link, which is the only place the probe is
        // scheduled. The dump is eight lines of readout and stays behind the Test Centre domain.
        //
        // A silent return here is what made an MG capture unreadable:
        // the puffin chars discovered, never subscribed, and no way to tell the app declined from the
        // strap refusing — opposite meanings for #1635. Once per link, because this path is retried.
        if (!link.unbondedProbeSkipLogged) {
            link.unbondedProbeSkipLogged = true
            // The SAME values the gate just refused on, not a second read of each. `didBond` and the
            // rest are @Volatile and the pref is a live file read, so re-reading them here could
            // explain the skip with a state that is no longer the one that caused it.
            unbondedProbeSkippedLine(
                isWhoop5 = isWhoop5Now,
                optedIn = optedInNow,
                bonded = bondedNow,
                helloWrittenThisLink = helloWrittenNow,
                alreadyProbedThisLink = alreadyProbedNow,
                previouslyRefused = refused,
                silentLinksSoFar = silentLinksNow,
                inconclusiveLinksSoFar = inconclusiveLinksNow,
            )?.let { log(it, com.noop.testcentre.TestDomain.CONNECTION) }
        }
        return
    }
    // Stand aside while the DIS chain still holds the one serialized GATT queue. The fixed 6s delay
    // this used to rely on was chosen by reasoning and was wrong: a capture caught the chain still
    // running at 7s, every CCCD write returning busy, all four abandoned after the shared retry
    // budget, and the link yielding no answer. Waiting on the actual signal costs a second and
    // removes the guess.
    if (unbondedProbeShouldWaitForDis(link.disChainInFlight, link.unbondedProbeDeferrals)) {
        link.unbondedProbeDeferrals++
        if (link.unbondedProbeDeferrals == 1) log(unbondedProbeWaitingForDisLine())
        handler.removeCallbacks(link.unbondedProbeStartRunnable)
        handler.postDelayed(link.unbondedProbeStartRunnable, UNBONDED_PROBE_DEFER_MS)
        return
    }
    if (link.disChainInFlight) log(unbondedProbeStoppedWaitingLine(link.unbondedProbeDeferrals))
    val svc = g.getService(WHOOP5_SERVICE) ?: return
    // Claim the link BEFORE queueing, so a keep-alive drain landing between the two cannot start a
    // second probe against the same four characteristics.
    link.unbondedProbeStartedThisLink = true
    var queued = 0
    for (u in WHOOP5_NOTIFY_CHARS) svc.getCharacteristic(u)?.let { commands.cccdQueue.add(it); queued++ }
    // An empty queue drains INSTANTLY to the probe's own completion branch, which would announce
    // "puffin chars subscribed — the strap serves them on an unencrypted link" having subscribed
    // nothing at all. That is a fabricated finding in the one log this experiment exists to produce,
    // so the claim is made only once there is something behind it.
    if (queued == 0) {
        log("Unbonded offload probe: the strap exposes none of the puffin notify chars on this link" +
            " — nothing to subscribe, so there is no question to ask (#1635)")
        return
    }
    link.unbondedProbeSubscribing = true
    link.unbondedProbeSubscribed = 0
    link.unbondedProbeEvidence = UnbondedProbeEvidence.NONE
    log(unbondedProbeStartLine())
    drainCccdQueue(g)
}

/**
 * Stage 1 came back refused — the answer the probe exists to obtain.
 *
 * Latched per device so the strap declines once rather than on every reconnect, with the same carve-out
 * [noteReadFailure] makes: a link with an OS pairing in flight can fail a descriptor write for reasons
 * that are ours, not the strap's, and latching that would blame the strap for our own timing forever.
 */
internal fun WhoopClientAssembly.noteUnbondedProbeRefused(uuid: java.util.UUID, status: Int) {
    link.unbondedProbeSubscribing = false
    link.unbondedProbeAwaitingReply = false
    log(puffinSubscribeRefusedLine(uuid.toString(), gattStatusLabel(status)))
    if (link.explicitBondRequestedThisLink) {
        log("Unbonded offload probe: not latching that refusal — a pairing was requested on this link," +
            " so the failure is not attributable to the strap (#1635)")
        return
    }
    runCatching {
        unbondedOffloadRefusedPrefKey(link.lastDeviceAddress)?.let {
            context.getSharedPreferences(com.noop.prefs.NoopPrefs.NAME, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(it, true).apply()
        }
    }
}

/**
 * Charge one link that subscribed the puffin characteristics and produced no answer, retiring the
 * probe for this strap when the budget runs out.
 *
 * Both the "asked and heard nothing" path and the "link died mid-probe" path end here, and they must:
 * a quiet link and a link torn down by the very subscriptions we wrote are the same evidence about
 * this strap. Counting only the first is how the probe kept re-running across 24 connects.
 */
internal fun WhoopClientAssembly.chargeUnbondedProbeSilence() {
    val spent = link.unbondedProbeSilentLinks + 1
    setUnbondedProbeSilentLinks(spent)
    if (unbondedProbeStillWorthAsking(spent)) return
    log(unbondedProbeGaveUpLine(spent))
}

/**
 * Stage 2: the subscriptions landed, so ask the strap a read-only question.
 *
 * GET_CLOCK and not GET_DATA_RANGE, and certainly not SET_CLOCK. It changes nothing on the strap, so a
 * strap that turns out not to be listening has had nothing done to it — and a COMMAND_RESPONSE to it is
 * the first evidence in this whole thread that a puffin command written over an unencrypted link is
 * parsed and answered rather than merely handed to the controller.
 */
internal fun WhoopClientAssembly.askUnbondedProbeQuestion() {
    link.unbondedProbeAwaitingReply = true
    link.unbondedProbeAskedAtMs = diagnostics.diagnosticElapsedClock()
    log(unbondedProbeAskingLine(
        subscribed = link.unbondedProbeSubscribed,
        total = WHOOP5_NOTIFY_CHARS.size,
        waitMs = UNBONDED_PROBE_REPLY_WAIT_MS,
    ))
    // WITHOUT response, and that is not a detail. A with-response write to fd4b0002 is precisely what
    // the CLIENT_HELLO does, and on this strap it never completes - leaving writeInFlight set and the
    // whole write queue starved behind a callback that is never coming. Using it here would risk the
    // working live-HR state to ask a question that does not need it: the evidence this probe wants is
    // the strap's own COMMAND_RESPONSE arriving on the notify chars, not an ATT acknowledgement of the
    // write. DISABLE_ALARM and TOGGLE_REALTIME_HR already go out this way on exactly these links.
    send(CommandNumber.GET_CLOCK, byteArrayOf())
    handler.removeCallbacks(link.unbondedProbeVerdictRunnable)
    handler.postDelayed(link.unbondedProbeVerdictRunnable, UNBONDED_PROBE_REPLY_WAIT_MS)
}

/**
 * Stage 2's verdict, and the handover to the ordinary offload if it passed.
 *
 * Runs on the timeout OR early on the first COMMAND_RESPONSE; [unbondedProbeAwaitingReply] makes it
 * once-only, so the timer firing after an early success is a no-op rather than a second verdict.
 *
 * On success this sets [connectHandshakeDone] and NOTHING else about the bond state. `didBond` stays
 * false deliberately: it is the record of an acked CLIENT_HELLO, which did not happen, and every one of
 * its readers — the bond watchdog, the never-bonded self-drop counter, the stale-pairing guide — is
 * reasoning about a handshake, not about whether history can flow. Setting it to unlock the offload is
 * exactly the false-bond bug of 28 Aug, arrived at deliberately instead of by accident.
 */
internal fun WhoopClientAssembly.concludeUnbondedProbe() {
    if (!link.unbondedProbeAwaitingReply) return
    link.unbondedProbeAwaitingReply = false
    val waited = diagnostics.diagnosticElapsedClock() - link.unbondedProbeAskedAtMs
    if (link.unbondedProbeEvidence != UnbondedProbeEvidence.ANSWERS_COMMANDS) {
        log(unbondedProbeSilentLine(
            waitedMs = waited,
            sawNotifications = link.unbondedProbeEvidence == UnbondedProbeEvidence.SERVES_NOTIFICATIONS,
        ))
        // Not the refusal latch: the subscriptions were accepted, so this says the strap did not
        // answer THIS time, and the carve-out the refusal path makes for a pairing in flight would
        // apply here with less certainty, not more. Once-per-LINK does not bound it either — the probe
        // re-runs on every reconnect — so silence spends a budget rather than writing a verdict from
        // an ambiguous result. The budget is persisted, because the process is not a bound.
        chargeUnbondedProbeSilence()
        return
    }
    log(unbondedProbeAnsweredLine())
    log(unbondedProbeBacklogCaveatLine())
    // A genuine answer clears the silence budget: whatever the quiet links were, they were not this
    // strap declining to talk, and a later reconnect — or a later app launch — must not inherit
    // their count.
    setUnbondedProbeSilentLinks(0)
    // #1804: a genuine answer also clears the inconclusive budget — the local teardowns were not
    // this strap refusing either, and the probe has now reached a conclusion.
    setUnbondedProbeInconclusiveLinks(0)
    // The proven 5/MG handshake tail, minus the hello that cannot happen: clock the strap, then offload.
    // Clock-before-history is mandatory — an un-clocked 5/MG discards sensor data rather than banking it
    // — and it is only reached here because the strap has just demonstrated it answers commands.
    if (!linkEvent(LinkInput.HandshakeReady(receiveOnly = true))) return
    // requestSync gates on state.linkEstablished (bonded, or 5/MG standard-profile HR flowing) - the
    // first plausible reading over the standard profile. A strap sitting on a charger streams no
    // HR, so without this the probe would succeed, announce it, and then be refused by a second gate
    // in silence - on exactly the strap you would reach for history sync on. Same flag the live-HR
    // path sets (hrLinked: "the link is established"). Neither bonded nor encryptedBond is set: a
    // successful unencrypted offload is not evidence of pairing and must not unlock bonded-only writes.
    projection._state.update { it.copy(hrLinked = true) }   // link established; NOT bonded: an unencrypted offload is no evidence of pairing
    // Deliberately NOT startKeepAlive(), which the live-HR path pairs with this same flag. The
    // keep-alive bounces a link that has been quiet for 120s, and a strap on a charger with no offload
    // yet running is exactly that - so arming it here would tear down the stable link this probe spent
    // three stages establishing. The link needs no keep-alive to be probed; it needs to be left alone.
    // Also without response, for the reason above. The bonded tail uses with-response here, but it
    // runs on a link that completed a handshake; this one has proved only that the strap ANSWERS, not
    // that it acknowledges. The offload that follows still writes GET_DATA_RANGE and
    // SEND_HISTORICAL_DATA with response through the ordinary path, so if with-response is the thing
    // this strap will not do, the log separates that cleanly from the stages above rather than
    // wedging the queue before any of them can be read.
    send(CommandNumber.SET_CLOCK, SetClockPayload.withSubseconds(System.currentTimeMillis()))
    send(CommandNumber.GET_CLOCK, byteArrayOf())
    if (!history.backfillStarted) {
        history.backfillStarted = true
        runOnThisLink(INITIAL_BACKFILL_DELAY_MS) { requestSync(BackfillTrigger.CONNECT) }
        startBackfillTimer()
    }
}

/**
 * Record what a puffin frame proves while the probe is listening.
 *
 * Called from the notify handler on the binder thread, which is why the conclusion hops to the main
 * looper: [concludeUnbondedProbe] queues GATT writes and touches handler-scoped timers.
 */
internal fun WhoopClientAssembly.noteUnbondedProbeFrame(parsed: com.noop.protocol.ParsedFrame) {
    if (!link.unbondedProbeAwaitingReply) return
    link.unbondedProbeEvidence = strongerProbeEvidence(
        link.unbondedProbeEvidence,
        unbondedProbeEvidenceOf(ok = parsed.ok, crcOk = parsed.crcOk, typeName = parsed.typeName),
    )
    if (link.unbondedProbeEvidence == UnbondedProbeEvidence.ANSWERS_COMMANDS) {
        handler.post(link.unbondedProbeVerdictRunnable)
    }
}

/**
 * Resolve + log the 5/MG hardware variant from whatever DIS strings have landed (#520). Diagnostic
 * only — nothing gates on it yet.
 *
 * The serial is a device identifier, so ONLY its 3-character prefix is logged (that is the entire
 * information content here) — never the full string, which would end up in a shareable strap log.
 */
internal fun WhoopClientAssembly.noteWhoop5VariantFromDis(g: BluetoothGatt) {
    val variant = Whoop5Variant.from(diagnostics.disSerial, diagnostics.disHwRev, diagnostics.disModelNumber)
    probes._whoop5Variant.value = variant   // #520/#891: publish so MG-only UI can gate on it
    val prefix = diagnostics.disSerial?.trim()?.uppercase()?.take(3) ?: "?"
    log("DIS: serialPrefix=$prefix hwRev=${diagnostics.disHwRev ?: "?"} -> variant=${variant.label}")
    // The ledger keeps the serial's three-character prefix only (the accumulator cuts it), and says
    // "unresolved" rather than guessing when the strings do not decide the variant.
    diagnostics.activeLinkSession?.setDis(
        model = diagnostics.disModelNumber, hwRev = diagnostics.disHwRev, serial = diagnostics.disSerial,
        variant = if (variant == Whoop5Variant.UNKNOWN) com.noop.ble.ledger.LinkIdentity.VARIANT_UNRESOLVED else variant.label,
    )
    reconcileModelFromAttestation(variant)
    // #1303: hand the strap's OWN serial up so the coordinator can re-point this pairing onto a stable
    // `whoop-<serial>` id. Emitted, not acted on here, mirroring how the Oura source reports its serial:
    // adoption re-points the ACTIVE device and tears down the very connection this callback runs inside.
    diagnostics.disSerial?.let { dispatchSerialForOrigin(it, captureSerialOrigin(g)) }
    replayPendingImuStopIfReady()
    runReadyReplacement()
}

/** The strap's own DIS attestation is ground truth (a WHOOP 4.0 never attests a 5AM/5AG serial). When
 *  it positively identifies a 5-generation strap but the active registry row still resolves to WHOOP
 *  4.0 — a wrong Add-Device pick, or a legacy "4.0" row — correct the model so the Devices display and
 *  the forRegistryModel-driven skin-temp raw->°C scale (#938) stop treating a 5.0 as a 4.0. Extends the
 *  #716 stamp (which only fixed the "WHOOP" placeholder). ONE-DIRECTIONAL: attestation can only upgrade
 *  4.0->5.0, never the reverse, and once corrected the guard no longer matches, so it self-limits.
 *  Twin of Swift `reconcileModelFromAttestation`. */
internal fun WhoopClientAssembly.reconcileModelFromAttestation(variant: Whoop5Variant) {
    if (variant == Whoop5Variant.UNKNOWN) return
    val attestingAddress = link.lastDeviceAddress
    if (attestingAddress == null) {
        // Should not happen - the attestation arrives on a connected link - but a silent return here
        // would be one more path that goes quiet exactly when something is off.
        log("DIS attestation (variant=${variant.label}) not applied — the connected strap's address is unknown")
        return
    }
    ioScope.launch {
        // Correct the row the attestation CAME FROM, never merely "whichever is active". Those are the
        // same device on a single-strap install, and different ones the moment somebody pairs a 4.0
        // alongside a 5/MG and leaves the 4.0 active - at which point relabelling by status would
        // rewrite the 4.0's row to "WHOOP 5.0 / MG" on the strength of the OTHER strap's DIS block.
        //
        // This mattered from the first day it could run: the variant only became resolvable once the
        // model number was read (#520), so before that this path returned early on UNKNOWN every time
        // and the mis-targeting was never reachable. Widening the resolver is what makes it live.
        val devices = try {
            repository.pairedDevices().filter { it.status != "archived" }
        } catch (e: com.noop.core.CoreDb.SqlException) {
            log("DIS attestation: could not read paired devices (${e.message})")
            return@launch
        }
        val byAddress = devices.firstOrNull {
            it.peripheralId?.equals(attestingAddress, ignoreCase = true) == true
        }
        // Fall back to the sole paired strap when no row carries the address yet. That is not a guess:
        // with exactly one non-archived device there is nothing else the attestation could have come
        // from. It matters because `peripheralId` is NULL on the seeded row until the strap is adopted,
        // which is precisely the single-strap install this correction was written for - matching on
        // address alone would have quietly stopped correcting the case it exists to fix.
        // The fallback requires the sole row to be UNADOPTED. "One device, so it must be the one
        // attesting" holds only while that row has never been bound to an address; a row that HAS one
        // and does not match is a different strap, and relabelling it is the corruption this guard
        // exists to prevent. That is not hypothetical - adding a 5/MG to an install whose only row is
        // a 4.0 reaches here before the new strap is registered.
        val attesting = byAddress ?: devices.singleOrNull()?.takeIf { it.peripheralId == null }
        if (attesting == null) {
            // Several straps and none owns this address: the attestation cannot be attributed, and
            // correcting SOMETHING would be worse than correcting nothing. Say which, and stop.
            log("DIS attestation (variant=${variant.label}) not applied — ${devices.size} paired devices" +
                " and none carries this strap's address, so it cannot be attributed")
            return@launch
        }
        if (DeviceFamily.forRegistryDevice(attesting.model, attesting.brand) == DeviceFamily.WHOOP4) {
            repository.setDeviceModel(attesting.id, "WHOOP 5.0 / MG")
            log("Corrected device model \"${attesting.model}\" -> \"WHOOP 5.0 / MG\" from DIS attestation (variant=${variant.label})")
        }
    }
}

/** Persist the WHOOP family that actually advertised so a later launch/scan starts on the right
 *  service — what makes a one-time fallback rotation stick, and drives the Settings 5/MG-controls
 *  gate off the ACTUALLY-CONNECTED strap (not a stale device-list default). Mirrors macOS
 *  `UserDefaults.set(rawValue, forKey: "selectedWhoopModel")`. Self-contained in the shared
 *  noop_prefs store; failures are non-fatal (the rotation still worked this session). (PR#195)
 *
 *  On a genuine FAMILY switch (4.0 ↔ 5/MG) it also clears the 5/MG-only experimental toggles via
 *  [PuffinExperiment.resetFiveMGGatedProbes], so a 5/MG-only probe (raw capture, R22 deep-data
 *  write, broadcast-HR write) can't stay enabled across a switch and get applied to the wrong,
 *  unsupported strap. Same-family reconnects don't reset (the previous == new guard). */
internal fun WhoopClientAssembly.persistSelectedModel(model: WhoopModel) {
    try {
        val prefs = NoopPrefs.of(context)
        val previous = prefs.getString("noop.selectedWhoopModel", null)
        prefs.edit().putString("noop.selectedWhoopModel", model.name).apply()
        // Compare the GATT SERVICE, not the enum name — the service UUID is what actually
        // distinguishes the two families. Identical today (WhoopModel is exactly WHOOP4 and
        // WHOOP5_MG), but Whoop5Variant already tells MG from plain 5.0 at the hardware level; if
        // that ever becomes a third WhoopModel it would share WHOOP5_SERVICE, and a name compare
        // would then reset the probes on a 5.0 <-> MG switch — same family, must not reset.
        // runCatching: an unrecognised persisted string is a stale pref, not a family change.
        val previousService = previous?.let { runCatching { WhoopModel.valueOf(it).service }.getOrNull() }
        if (previousService != null && previousService != model.service) {
            // Family actually changed — untick the family-gated probes so nothing carries over.
            // Its own runCatching: the persist above has ALREADY succeeded by this point, so letting
            // a failure here fall into the outer catch would log "couldn't persist" about a write
            // that worked, and hide which half actually broke.
            runCatching { PuffinExperiment.from(context).resetFiveMGGatedProbes() }
                .onSuccess {
                    log("Strap family switched ($previous → ${model.name}) — reset 5/MG-only " +
                        "experimental toggles (protocol probes, raw capture, deep-data, broadcast HR) to off.")
                }
                .onFailure {
                    log("Strap family switched ($previous → ${model.name}) but couldn't reset the " +
                        "5/MG-only toggles: ${it.message} — they may still be on for the wrong family.")
                }
        }
    } catch (t: Throwable) {
        log("Couldn't persist selected model: ${t.message}")
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.stopScan() {
    if (dispatchGattCallback { stopScan() }) return
    scanOwner.cancel()
    handler.removeCallbacks(link.scanFallbackRunnable)
    link.activeScan = null
    // Sightings can have a registry read or listening window outstanding after Android stops.
    target.scanGeneration++
    handler.removeCallbacks(target.strapListenRunnable)
    target.strapClaimReadInFlight = false
    target.strapListening = false
    target.entryNamesStrap = null
    target.heardStraps.clear()
    if (!link.scanning && link.scanCleanup.isEmpty()) return
    link.scanning = false
    projection._state.update { it.copy(scanning = false) }
    link.scanCleanup.removeAll { callback ->
        try {
            link.scanner?.stopScan(callback)
            true
        } catch (t: Throwable) {
            log("stopScan threw: ${t.message}")
            false
        }
    }
}



/** #313: does the OS still hold [address]'s ACL? getConnectedDevices returns a band the OS keeps
 *  GATT-connected — co-resident with the official WHOOP app — even after it stops advertising, so this
 *  is the "contended, not out of range" signal. Model-agnostic (4.0 + 5.0), matched by exact address.
 *  Fails SAFE to false (→ normal attempt-count escalation, the pre-#313 behaviour) on any lookup issue,
 *  so a detection gap can never be worse than before. */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.isStrapAclHeld(address: String): Boolean = try {
    link.bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT)
        ?.any { it.address.equals(address, ignoreCase = true) } == true
} catch (se: SecurityException) {
    false
}

/** The strap this install NAMES, if the phone already holds it: GATT-connected here, bonded in
 *  [bondedWhoopDevice]. Android multiplexes one ACL across GATT clients, so a band connected to another
 *  app is still returned by getConnectedDevices even after it stops advertising, and a client can
 *  attach to it without a scan. Matched by the pin and nothing else, whatever family it is; no pin
 *  means no short cut. Fails open to a scan on any lookup problem. (#78 fork) */
@SuppressLint("MissingPermission")
// Both helpers answer ONE question: is the strap this install names already in the phone's hands, so a
// connect can skip the scan? They used to answer a looser one — "is any WHOOP around whose name does not
// start with WHOOP 4" — and that cost a tester two days. His phone still held the Bluetooth bond with his
// wife's WHOOP 5, so every Connect attached to her strap without scanning, failed her bond, and never
// looked for either of his own 4.0s; the name test excluded those by construction, and matched her 5
// merely because its serial does not begin with a 4. Now the pin decides, as it does in the scan: no
// named strap means no short cut, so the scan runs and `StrapClaim` can ask which strap is the wearer's.
// iOS resolves the same question by WHOOP service rather than by name (`retrieveConnectedPeripherals`),
// which is why a 4.0 was never unreachable there; matching the pinned address is the same answer without
// Android needing a service lookup it cannot do before connecting.

internal fun WhoopClientAssembly.getConnectedWhoopDevice(): BluetoothDevice? = try {
    val preferred = target.preferredAddress
    if (preferred == null) null
    else link.bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT)
        ?.firstOrNull { it.address.equals(preferred, ignoreCase = true) }
} catch (se: SecurityException) {
    null
}

internal fun WhoopClientAssembly.bondedWhoopDevice(): BluetoothDevice? = try {
    val preferred = target.preferredAddress
    if (preferred == null) null
    else link.adapter?.bondedDevices?.firstOrNull { it.address.equals(preferred, ignoreCase = true) }
} catch (se: SecurityException) {
    null
}

/** Record which local path is about to drop the link. Unconditional rather than gated on the test
 *  mode, because the clear in the connect path is ungated too - gating one and not the other is what
 *  let a previous session's origin survive. Four of the five call sites pass a literal; `safeGatt`
 *  interpolates the failing op, but that is an exception path where a String allocation is noise
 *  against the teardown it is about to perform. None of the five is on a per-record path. */
internal fun WhoopClientAssembly.noteLocalTeardown(origin: String) {
    link.closingGatt = link.gatt
    invalidateSerialLink()
    link.lastLocalTeardown = origin
}

/** Bump the attempt counter and return the next backoff delay. Called from the disconnect path
 *  via [ReconnectPolicy] (the stale-bond branch keeps its fixed 3s and counts nothing). */
internal fun WhoopClientAssembly.decideReconnect(
    status: Int,
    bond: LinkReconnectBond,
    aclHeld: Boolean = false,
): LinkReconnectDecision {
    val silenceMs = if (livePersistence.lastDataAtMs == 0L) 0L else (diagnostics.diagnosticElapsedClock() - livePersistence.lastDataAtMs).coerceAtLeast(0L)
    val d = linkController.decideReconnect(status, bond, silenceMs, link.failedReconnectAttempts, aclHeld)
    if (d.countsAttempt) link.failedReconnectAttempts++
    return d
}

/** Clear the backoff so the next reconnect starts back at the 3s base — fired on a successful
 *  connect and on an explicit user-driven Connect (which must not inherit an accumulated delay). */
internal fun WhoopClientAssembly.resetReconnectBackoff() {
    link.failedReconnectAttempts = 0
    link.lastDisconnectWasAclHeld = false
}

/** Schedule an involuntary reconnect [action] after [delayMs], replacing any already-pending timer.
 *  When it fires the action is skipped if we've been told to stop (intentional teardown / bond-loop
 *  pause) OR we're already connected-or-connecting — a stale timer must never tear down a live link. */
internal fun WhoopClientAssembly.scheduleReconnect(delayMs: Long, action: () -> Unit) {
    cancelPendingReconnect()
    val r = Runnable {
        link.pendingReconnectRunnable = null
        // #78 hole-3: a timer in flight when the give-up trips must not fire an extra attempt.
        if (link.intentionalDisconnect || link.autoReconnectPausedForBondLoop) return@Runnable
        // A reconnect that fires AFTER we've re-linked (user Connect / radio-on beat the timer) must
        // not reset+close the live connection or start a redundant scan. handleDisconnect nulls `gatt`
        // and sets connected=false BEFORE scheduling, so a genuinely-disconnected state still proceeds.
        if (link.gatt != null || projection._state.value.connected) return@Runnable
        action()
    }
    link.pendingReconnectRunnable = r
    handler.postDelayed(r, delayMs)
}

/** Cancel any pending involuntary reconnect — a real (re)connect superseded it. */
internal fun WhoopClientAssembly.cancelPendingReconnect() {
    link.pendingReconnectRunnable?.let { handler.removeCallbacks(it) }
    link.pendingReconnectRunnable = null
    // #2406: a passive wait that was called off is not one that was outstanding when a link came up.
    // The STATE_CONNECTED handler reports BEFORE it calls this, so the wait it describes is the one
    // that was still pending at that moment; every other caller (a user Connect, the launch
    // auto-reconnect, a radio-on re-arm) is superseding the wait, and the log should not later credit
    // it to whichever connect happened to win.
    link.passiveReconnectSinceMs = null
}

/** Run [action] after [delayMs], but ONLY if the SAME continuous connection is still up when it fires.
 *  A reconnect (or bond-loop cycle) bumps [connectGeneration], so a transient cycle-connect can't
 *  satisfy the guard even though the device address is identical across cycles. Used by the
 *  STATE_CONNECTED re-pair-guide clear (#711) — clear the guide only once the link proves it survived
 *  the bond-loop's quick-timeout window. */
internal fun WhoopClientAssembly.runIfConnectionSurvives(delayMs: Long, action: () -> Unit) {
    val gen = history.connectGeneration
    handler.postDelayed({
        if (projection._state.value.connected && history.connectGeneration == gen) action()
    }, delayMs)
}

/** Clear the pairing-hint streak + any published hint for a FRESH user-initiated Connect (#78). Kept
 *  off the involuntary-reconnect path on purpose: the streak must SURVIVE automatic reconnects (like
 *  the #52 pinnedBondRefusals counter) so it can accumulate to the threshold across the strap dropping
 *  and re-bonding. Only an explicit user tap (AppViewModel.connect) starts it over. Public so the
 *  ViewModel can call it; a thin wrapper over the private [clearPairingHint].
 *
 *  #1635: does NOT drop the hello-suppression latch. The fresh handshake attempt a Connect grants is
 *  carried by [helloRetryRequested], not by clearing the latch, so keeping it costs the user nothing —
 *  and clearing it un-suppressed every AUTOMATIC reconnect that followed, which is what re-paid the
 *  full five refusals on every tap. Apple has always cleared it on a genuine bond and on forget only;
 *  this is the twin of that. */
internal fun WhoopClientAssembly.clearPairingHintForUserConnect() = clearPairingHint(genuineBond = false)

@SuppressLint("MissingPermission")
/** #1095 diagnostic: the 5/MG bond state at a watchdog fire, so a "connects + reads battery but never
 *  streams health data" report is legible. `writeInFlight=true` here is the smoking gun — the
 *  CLIENT_HELLO confirmed write never got its `onCharacteristicWrite` callback, i.e. the strap went
 *  SILENT (no ACK, and no 5/15 bond refusal that would have surfaced the pairing hint), so the watchdog
 *  is tearing the link down blind. `family=WHOOP5 encryptedBond=false` alongside confirms the 5/MG
 *  never authenticated. Diagnostic-only string; no behaviour change. */
internal fun WhoopClientAssembly.bondWatchdogContext(): String =
    "(family=${link.connectedFamily} writeInFlight=${commands.writeInFlight} didBond=${link.didBond} " +
        "encryptedBond=${projection._state.value.encryptedBond})"

internal fun WhoopClientAssembly.onBondWatchdog() {
    // Already bonded (or torn down) — nothing wedged; the cancel sites normally beat us here, but
    // a late post on a binder-pool thread could still fire, so re-check before bouncing.
    if (link.didBond || link.gatt == null) return
    if (operations.activeKind == GattOpKind.DISCOVERY || commands.cccdInFlight || (commands.writeInFlight && commands.expectedWrite != null)) {
        armBondWatchdog()
        return
    }
    // #971: count this bounce. If it crosses the cap, the handshake is genuinely stuck (a slow-but-
    // healthy bond would have landed inside one of the escalating windows by now), so STOP bouncing:
    // a WHOOP 4.0 that connects but never finishes the bond just loops forever otherwise (bond → 7s →
    // our own gatt.disconnect() reports status 0x16 → reconnect → bond → 7s …, and STATE_CONNECTED
    // zeroes the reconnect backoff every cycle so nothing ever backs off). Instead surface the SAME
    // re-pair guide the stale-bond / #617 paths show and PAUSE auto-reconnect (reusing the #747/#844
    // machinery [handleDisconnect] already honours) so the battery stops draining. A user Connect or a
    // genuine bond re-arms it via [bondWatchdogBackoff].reset().
    // Only a link with somewhere to WRITE the handshake can speak for bonding, and
    // [commandChannelReady] is already the resolver for that question. Two ways to lack one, both
    // live on a 5/MG at range: discovery has not returned yet (the window can expire on a 14-17s MTU
    // negotiation alone, against a 1.5s expected wait), or it returned without the custom service.
    // Counting either walked the give-up to a 5h 57m auto-reconnect pause that blamed a strap which
    // had not been asked anything. The window still escalates either way — a slow link should get
    // longer — which is why the two counters are separate.
    val attributable = deviceCommands.commandChannelReady
    val gaveUp = linkController.recordBondBounce(attributable = attributable)
    // Bounded in BOTH directions. Excusing these from the pairing give-up without capping them would
    // trade a wrong 6-hour pause for an endless bounce loop — the drain #971 exists to end. Different
    // consequence though: stand the watchdog down and LEAVE THE LINK UP. Auto-reconnect keeps running
    // because a weak link is transient, and the standard HR profile on that link may be the only data
    // a strap that cannot bond will ever give (#1635).
    if (!attributable && linkController.shouldStopBouncingWithoutCommandChannel()) {
        // The trade, stated rather than left to be discovered: the watchdog is down for the REST of
        // this link, so if discovery finally returns and a handshake does go out on it, nothing times
        // that handshake out. Acceptable, because the alternative was bouncing forever, and a stuck
        // handshake still ends in the supervision timeout the log is already full of. The next link
        // re-arms at its own discovery.
        log("Service discovery still had not returned after " +
            "${linkController.bondUnattributableBounces} bounces — standing the watchdog down for " +
            "the rest of this link instead of bouncing again. Auto-reconnect is NOT paused: nothing " +
            "here is evidence about pairing, and the link is left up in case live HR is still " +
            "arriving on it. " + bondWatchdogContext())
        cancelBondWatchdog()
        return
    }
    link.intentionalDisconnect = false
    if (gaveUp) {
        // attributableBounces, not consecutiveBounces: the threshold is measured against the former,
        // so quoting the latter would claim more handshake attempts than were made — the same
        // over-claim, in the line that tells the user to go re-pair.
        log("Bond handshake never completed after ${linkController.bondAttributableBounces} escalating " +
            "tries (${linkController.bondConsecutiveBounces} link bounces in total, the rest before " +
            "the command channel existed) " + bondWatchdogContext() +
            " — pausing auto-reconnect and surfacing the re-pair guide (#971)")
        linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
        standingConnectWhilePausedIfDue()
        if (projection._state.value.reconnectGuide == null) {
            projection._state.update { it.copy(
                reconnectGuide = """
                Your strap connects but never finishes pairing with NOOP. This is almost always a stale Bluetooth pairing, usually after a WHOOP firmware update, or the official WHOOP app holding the strap. NOOP works fine once it's re-paired:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and tap Connect.
                """.trimIndent()
            ) }
        }
    } else {
        // Two different findings, so two different sentences. Saying "bond handshake stuck" for a link
        // that never finished discovery names a cause that was never reached — the attribution rule,
        // and the reason this whole branch was rewritten.
        log(
            if (attributable) {
                "Bond handshake stuck for ${linkController.currentBondWindowMs() / 1000}s — bouncing " +
                    "link to retry (attempt ${linkController.bondConsecutiveBounces}, #50/#971) " +
                    bondWatchdogContext()
            } else {
                "Service discovery had not returned after " +
                    "${linkController.currentBondWindowMs() / 1000}s — bouncing link to retry (attempt " +
                    "${linkController.bondConsecutiveBounces}, #50/#971). NOT counted toward the " +
                    "re-pair give-up: nothing was discovered and no handshake was written, so this says " +
                    "nothing about whether the strap will bond. Usually a weak link — check the RSSI " +
                    "and the MTU settle time above. " + bondWatchdogContext()
            },
        )
        // #1095: a 5/MG whose CLIENT_HELLO confirmed write never ACKs (writeInFlight still true, never
        // bonded) gets NEITHER the 5/15-refusal pairing hint NOR — until the 4-bounce give-up — the
        // re-pair guide, so it loops for ~46s with no advice. Surface a 5/MG-tailored re-pair guide on
        // the 2nd such SILENT bounce (the usual cause is the official app still holding the strap).
        // Guidance STRING ONLY — the loop is unchanged (the give-up still pauses at the cap, and its own
        // `reconnectGuide == null` check won't overwrite this). Unpairing is the right first step for any
        // 5/MG that connects but never bonds, so surfacing it early is safe even before the capture.
        // attributableBounces, not consecutiveBounces: this guide is about a hello that went out and
        // was never answered, so a weak-link bounce that never reached the command channel must
        // neither advance it nor be counted in what it claims. Reading the total would surface a
        // "CLIENT_HELLO never acknowledged" guide off bounces where no hello existed, and reach the
        // threshold a link or two early.
        if (link.connectedFamily == DeviceFamily.WHOOP5 && !link.didBond && commands.writeInFlight &&
            linkController.bondAttributableBounces >= 2 && projection._state.value.reconnectGuide == null
        ) {
            log("WHOOP 5/MG: CLIENT_HELLO never acknowledged across ${linkController.bondAttributableBounces} silent bounces — surfacing the re-pair guide early (#1095)")
            projection._state.update { it.copy(reconnectGuide = """
                Your WHOOP 5.0/MG connects and reads battery, but never finishes pairing with NOOP, so no health data comes through. This is almost always the official WHOOP app still holding the strap (a 5.0 pairs with one phone at a time), or a stale Bluetooth pairing:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and tap Connect.
                """.trimIndent()) }
        }
    }
    // Drop the link either way: even on give-up we tear down the wedged GATT so it stops holding the
    // radio. gatt.disconnect() throwing on a dead binder (#314) must not crash from a timer — fall
    // through to a clean teardown if it does (mirrors the keep-alive bounce). When we gave up above,
    // [handleDisconnect] takes its paused branch and schedules NO reconnect; otherwise it backoff-
    // reconnects and [armBondWatchdog] arms the NEXT (wider) window from [bondWatchdogBackoff].
    noteLocalTeardown("bondWatchdog")   // #1020: name the origin of the localTerminate that follows
    try {
        link.gatt?.disconnect()   // → handleDisconnect → reset() (cancels this) → (paused | backoff reconnect)
    } catch (t: Throwable) {
        log("bond watchdog bounce: gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down")
        teardownAfterGattFailure()
    }
}

internal fun WhoopClientAssembly.armBondWatchdog() {
    handler.removeCallbacks(link.bondWatchdogRunnable)
    // #971: escalating window — base 7s on the first handshake, wider on each subsequent bounce, so a
    // slow-but-healthy WHOOP 4.0 bond isn't bounced forever at a too-tight window. The 0-bounce window
    // is exactly the historical BOND_WATCHDOG_MS, so the common first connect is unchanged.
    handler.postDelayed(link.bondWatchdogRunnable, linkController.currentBondWindowMs())
}

internal fun WhoopClientAssembly.cancelBondWatchdog() {
    handler.removeCallbacks(link.bondWatchdogRunnable)
}

/** A genuine bond this run: [address] is a live working strap (re-adopt target), and a bond proves no
 *  stale pin is wedging us — so clear the refusal streak. Twin of iOS `noteGenuineBond`. */
internal fun WhoopClientAssembly.noteGenuineBond(address: String?) {
    if (address != null) link.lastBondedAddress = address
    link.pinnedBondRefusals = 0
}

/** Count an encrypted-bond refusal IF it happened on the pinned strap, and once the streak reaches
 *  [PIN_BOND_REFUSAL_LIMIT] hand the pin to a different strap that bonded fine this run. [status] must
 *  be an insufficient-auth/encryption GATT code; other failures (BUSY, etc.) don't implicate the pin.
 *  No-op on the single-WHOOP path ([preferredAddress] null). Twin of the iOS didWriteValueFor block. */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.noteBondRefusalIfPinned(failedAddress: String?, status: Int) {
    if (!isInsufficientAuthStatus(status)) return
    if (link.didBond) return   // a refusal AFTER we already bonded this run isn't a stale-pin signal
    val pinned = target.preferredAddress ?: return                 // single-WHOOP: nothing to re-adopt
    if (failedAddress == null || !failedAddress.equals(pinned, ignoreCase = true)) return
    link.pinnedBondRefusals++
    log("Multi-WHOOP: pinned strap $pinned refused the encrypted bond (${gattStatusLabel(status)}, refusal ${link.pinnedBondRefusals}/$PIN_BOND_REFUSAL_LIMIT)")
    val working = link.lastBondedAddress
    if (link.pinnedBondRefusals >= PIN_BOND_REFUSAL_LIMIT && working != null && !working.equals(pinned, ignoreCase = true)) {
        readoptWorkingStrap(working = working, awayFrom = pinned)
    }
}

/** Break out of the dead-pin loop and re-adopt the live-bonding [working] strap (#52), away from the
 *  pinned [awayFrom] one that keeps refusing the encrypted bond. Clears [preferredAddress] so the scan
 *  stops filtering to the dead strap — [working] (and any other WHOOP) is then eligible — and drops the
 *  dead-pin link so the auto-rescan reconnects. On reconnect, STATE_CONNECTED republishes the strap's
 *  address on the [connectedPeripheralAddress] seam the SourceCoordinator observes, so the registry's
 *  identity adoption runs through its normal first-connect path. (The registry re-point itself lives in
 *  the SourceCoordinator; this BLE side just stops the loop and frees the working strap to connect.) */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.readoptWorkingStrap(working: String, awayFrom: String) {
    log("Multi-WHOOP: pinned strap $awayFrom unreachable after ${link.pinnedBondRefusals} bond refusals — re-adopting the live strap $working")
    link.pinnedBondRefusals = 0
    // Drop the dead pin so onScanResult no longer ignores every OTHER WHOOP. The app re-asserts a pin
    // from the registry on the next active-device change; until then any bonded WHOOP is acceptable
    // (the single-WHOOP default), which is exactly the recovery we want — [working] can now connect.
    target.preferredAddress = null
    link.lastDevice = null   // don't fast-path reconnect to the dead-pin handle; rescan picks the working strap
    // Bonding the dead-pin link is still in teardown here, so route through the normal scan-based
    // connect — onScanResult (pin now null) connects to the working strap when it advertises.
    resetReconnectBackoff()   // a deliberate re-adopt, not an out-of-range retry — start fresh
    link.intentionalDisconnect = false
    // #1040: the FIFTH local-teardown route, and the only one that was never stamped — so the status-22
    // drop it causes printed `via=unknown`, which the reason doc calls out as meaning exactly this: a
    // teardown path that exists and is not tagged. A multi-WHOOP re-adopt looks identical in the trace
    // to a bond-watchdog bounce without it.
    noteLocalTeardown("readopt")   // #1020
    try {
        link.gatt?.disconnect()   // drop the dead-pin link → handleDisconnect → rescan (pin cleared)
    } catch (t: Throwable) {
        log("re-adopt: gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down")
        teardownAfterGattFailure()
    }
}

/** True for the GATT statuses that mean the strap refused the encrypted bond: INSUFFICIENT_AUTHENTICATION
 *  (5) and INSUFFICIENT_ENCRYPTION (15) — the Android analogue of CoreBluetooth's "Encryption/Authentication
 *  is insufficient" error string the iOS #52 path keys on. */
internal fun WhoopClientAssembly.isInsufficientAuthStatus(status: Int): Boolean =
    status == GATT_INSUFFICIENT_AUTHENTICATION || status == GATT_INSUFFICIENT_ENCRYPTION

/** Count a WHOOP 5/MG encrypted-bond refusal toward the pairing-hint streak (#78) and, once it
 *  reaches [BOND_REFUSAL_HINT_THRESHOLD] with no genuine bond yet this session, publish concrete
 *  pairing-mode guidance. WHOOP 4 always reaches a genuine bond, so this is 5/MG-only (matching the
 *  iOS BLEManager, which only sets pairingHint on the puffin link). Independent of the multi-WHOOP
 *  pin recovery in [noteBondRefusalIfPinned], which is left untouched. The guidance is mirrored into
 *  [statusNote] (already rendered on the Live screen) so it surfaces with no UI-layer change. */
internal fun WhoopClientAssembly.noteBondRefusalForPairingHint(
    status: Int,
    failedAddress: String?,
    helloUnacked: Boolean = false,
) {
    // #1635: an unanswered CLIENT_HELLO is as much a refusal as an auth rejection, for the purpose of
    // giving up. It was invisible here because the gate tested only the status, and an unanswered
    // handshake presents as a plain local terminate - so the streak never grew and the loop never
    // stopped. The two signals stay SEPARATE below: only one of them supports naming a cause.
    val authRefusal = isInsufficientAuthStatus(status)
    if (!countsAsBondRefusal(authRefusal, helloUnacked, link.didBond, link.connectedFamily)) return
    link.bondRefusalStreak++
    if (link.bondGiveUp.gaveUp) {
        // #78 hole-4: a refusal during a paused-state salvage probe must not stomp the paused hint
        // back to the pairing hint (or flap the banner per probe). The streak keeps counting
        // silently; recordRefusal() below stays false (latched), so no epitaph spam either.
        log("WHOOP 5/MG: bond still refused during a paused-state probe (streak ${link.bondRefusalStreak}) - the give-up stays latched")
    } else if (link.bondRefusalStreak >= BOND_REFUSAL_HINT_THRESHOLD) {
        // Re-assert BOTH the canonical hint and the statusNote mirror on every over-threshold refusal.
        // STATE_CONNECTED clears statusNote on each reconnect, so a once-only set would leave the Live
        // status blank after a reconnect — re-asserting keeps the already-rendered surface in sync.
        if (projection._state.value.pairingHint == null) {
            log("WHOOP 5/MG: encrypted bond refused ${link.bondRefusalStreak} times — surfacing pairing guidance (#78)")
        }
        // PAIRING_HINT_TEXT names a specific cause (still bonded to the official app). Only an auth
        // refusal is evidence for that; an unanswered handshake is not, so it waits for the give-up's
        // honest paused hint rather than being told to close an app that may be irrelevant.
        if (authRefusal) {
            projection._state.update { it.copy(pairingHint = PAIRING_HINT_TEXT, statusNote = PAIRING_HINT_TEXT) }
        }
    }
    // #747 / #750: feed the same refusal into the give-up tracker. Once it crosses the higher threshold
    // (the pairing hint has had several cycles to be acted on), pause auto-reconnect so we stop hammering
    // a strap that can't bond, write the one-line epitaph (opaque hashed id only, no PII), and surface
    // the honest paused hint. A genuine bond or a manual reconnect re-arms it.
    // #1635: the two causes want different patience, for the same reason they want different
    // outcomes — see [giveUpThresholdFor]. Keyed on the same authRefusal as the branch below, so the
    // threshold and the treatment can never disagree about which kind of refusal this is.
    if (link.bondGiveUp.recordRefusal(giveUpThresholdFor(authRefusal, link.bondGiveUp.giveUpThreshold))) {
        // #1635: an unanswered handshake and an auth refusal want opposite treatment — see
        // [giveUpSuppressesHello]. Suppressing keeps a link that is streaming live HR; pausing is for a
        // strap that actively declined and cannot be helped by reconnecting.
        val opaque = BondRefusalGiveUp.opaqueId(failedAddress ?: "device")
        val suppress = giveUpSuppressesHello(authRefusal)
        if (suppress) {
            runCatching { com.noop.prefs.NoopPrefs.setHelloSuppressed(context, failedAddress, true) }
            log(BondRefusalGiveUp.helloSuppressedEpitaph(link.bondGiveUp.refusals, opaque))
        } else {
            linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
            // #1539: park the connect in the same breath as the pause, so this can end while backgrounded.
            standingConnectWhilePausedIfDue()
            log(BondRefusalGiveUp.epitaphLine(link.bondGiveUp.refusals, opaque))
        }
        // Each branch gets the hint that matches what it actually DID. The paused hints say
        // "auto-reconnect is paused"; on the suppression branch nothing is paused, so saying so would be
        // the same confidently-wrong diagnostic this issue has produced twice already (#1635).
        projection._state.update {
            it.copy(pairingHint = when {
                suppress -> BondRefusalGiveUp.helloSuppressedHint()
                authRefusal -> BondRefusalGiveUp.pausedHint()
                else -> BondRefusalGiveUp.pausedHintHandshakeUnanswered()
            })
        }
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            log("bond gaveUp refusals=${link.bondGiveUp.refusals} id=$opaque " +
                if (suppress) "(hello suppressed, staying connected)" else "(auto-reconnect paused)",
                com.noop.testcentre.TestDomain.CONNECTION)
        }
    }
}

/** Clear the pairing-hint streak + published hint after a genuine bond or a fresh connect. Also clears
 *  the mirrored [statusNote] only when it still carries the hint, so we never wipe an unrelated note. */
internal fun WhoopClientAssembly.clearPairingHint(genuineBond: Boolean = true) {
    link.bondRefusalStreak = 0
    // #1635: a genuine bond proves the handshake works on this strap — drop the suppression latch so a
    // later transient failure starts from a clean slate rather than inheriting an old verdict.
    //
    // Only a genuine bond. A user Connect passes false: it already gets its fresh attempt from
    // [helloRetryRequested], and dropping the latch as well left every automatic reconnect after that
    // attempt un-suppressed, so the give-up had to re-earn itself over five more refusals — ~55s of
    // link churn per tap, on a strap whose firmware cannot answer the handshake either way.
    if (pairingHintClearDropsSuppressionLatch(genuineBond)) {
        runCatching { com.noop.prefs.NoopPrefs.setHelloSuppressed(context, link.lastDeviceAddress, false) }
    }
    // #1635: the pairing request is asked again from here too, so its one-shot line must be able to
    // report a SECOND retirement. Without this the switch would go quiet for good after one round.
    link.explicitBondGiveUpLogged = false
    // #747/#750: a genuine bond or a fresh user connect re-arms auto-reconnect and clears the give-up.
    link.bondGiveUp.reset()
    // #971: a genuine bond or a fresh user connect also clears the bond-watchdog bounce streak, so the
    // next slow handshake starts back at the tight base window and can escalate afresh.
    linkController.resetBondWatchdog()
    if (link.autoReconnectPausedForBondLoop) linkEvent(LinkInput.Resume)
    if (projection._state.value.pairingHint != null) {
        projection._state.update {
            val clearedNote = if (it.statusNote == PAIRING_HINT_TEXT) null else it.statusNote
            it.copy(pairingHint = null, statusNote = clearedNote)
        }
    }
}

/** Start service discovery exactly once for the captured connection. */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.kickServiceDiscovery(g: BluetoothGatt, expectedGeneration: Int, reason: String) {
    val ops = link.gattOps
    if (!serviceDiscoveryAttemptAllowed(
            expectedGeneration = expectedGeneration,
            currentGeneration = history.connectGeneration,
            isCurrentGatt = link.gatt === g,
            connected = projection._state.value.connected,
            hasGattOps = ops != null,
        )
    ) return
    if (operations.defer(GattOpKind.DISCOVERY) { kickServiceDiscovery(g, expectedGeneration, reason) }) return
    if (!link.serviceDiscoveryKicked.compareAndSet(false, true)) return
    log("Discovering services ($reason)")
    // Arm the bonded-independent handshake watchdog (#50): from here the post-discovery bond/CCCD
    // phase runs, and it's the one connect stage that previously had no timeout. If [didBond] is
    // still false after BOND_WATCHDOG_MS, [onBondWatchdog] bounces the link. Cancelled on bond and
    // in reset/teardown. Once-per-connection because kickServiceDiscovery is idempotent.
    armBondWatchdog()
    // safeGatt: discovery on a dead binder (radio off, #314) tears down rather than crashing.
    if (!operations.submit(g, expectedGeneration, GattOpKind.DISCOVERY, null, GattQueue.TIMEOUT_MS) {
            safeGatt("discoverServices") { ops!!.discoverServicesCompat() }
        } && isCurrentLink(g, expectedGeneration)) retryDiscovery(g)
}

internal fun WhoopClientAssembly.retryDiscovery(g: BluetoothGatt) {
    if (link.discoveryRetried) {
        retireFailedSetup("service discovery failure")
        return
    }
    link.discoveryRetried = true
    link.serviceDiscoveryKicked.set(false)
    scheduleServiceDiscovery(g, history.connectGeneration, "discovery retry")
}

internal fun WhoopClientAssembly.scheduleServiceDiscovery(g: BluetoothGatt, expectedGeneration: Int, reason: String) {
    link.serviceDiscoveryRunnable?.let { handler.removeCallbacks(it) }
    val runnable = Runnable {
        link.serviceDiscoveryRunnable = null
        kickServiceDiscovery(g, expectedGeneration, reason)
    }
    link.serviceDiscoveryRunnable = runnable
    handler.postDelayed(runnable, DISCOVERY_RETRY_DELAY_MS)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectToDevice(
    device: BluetoothDevice,
    autoConnect: Boolean = false,
    /**
     * #1881: true when the decision to connect was ALREADY authorised upstream — the user's explicit
     * Connect, or a scan result, which can only exist because a gated-or-user scan is running. Every
     * other caller is automatic (the radio-on re-arm, the reconnect backoff, launch auto-reconnect
     * #67) and defaults to false, which is what the gate is for.
     *
     * Threaded rather than gated once upstream because, unlike Swift, these callers do NOT all funnel
     * through a single system entry point.
     */
    alreadyAuthorised: Boolean = false,
) {
    val target = target.whoopTarget
    if (dispatchGattCallback { openGatt(device, autoConnect, alreadyAuthorised, target) }) return
    openGatt(device, autoConnect, alreadyAuthorised, target)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.openGatt(
    device: BluetoothDevice, autoConnect: Boolean, alreadyAuthorised: Boolean, expected: WhoopTarget, lookupToken: Long? = null,
): Boolean {
    if (!alreadyAuthorised && (commands.handshakeRecoveryAttempts >= 3 || StrapResume.ownerStopped(context) ||
            !whoopConnectAllowed("connect-to-device"))) return false
    val opening = synchronized(target.whoopTargetLock) {
        if (!mayOpen(expected, lookupToken)) return false
        target.connectAttemptGeneration++
        expected.copy(link = null).also { target.whoopTarget = it }
    }
    closeSupersededDiagnosticLink()
    // Reset per-connection state (mirrors the Swift flags cleared on connect/disconnect).
    reset()
    if (!linkConnecting(autoConnect)) return false
    // Remember the device so a later dropout can reconnect straight to it (#61).
    link.lastDevice = device
    // Close any prior/pending GATT so a direct-reconnect attempt doesn't leak the old client.
    // close() can throw on a dead binder (#314); swallow it — we're replacing the handle anyway.
    try { link.gatt?.close() } catch (t: Throwable) { log("prior gatt.close() threw ${t.javaClass.simpleName} (ignored)") }
    // All callbacks, including legacy binder callbacks, are handled after publishing the new handle.
    link.gatt = null
    link.gattOps = null
    capture.cmdCharacteristic = null
    // Connection test mode: stamp when THIS GATT attempt began, so onConnectionStateChange reports the
    // latency of the attempt that just succeeded. Stamped here rather than in connect() (#1040): the
    // auto-reconnect path never calls connect(), so the mark went stale and `latencyMs` was measured
    // from the original user-initiated connect — #1040 reported latencyMs=7847081 (2.18 h) for a link
    // that came up 6 seconds after the previous drop, and it grows without bound the longer a reconnect
    // loop runs. Every GATT open passes through here, so every attempt
    // now gets a fresh mark. Latency is therefore GATT-attempt time, no longer including scan time on
    // the first connect. A plain timestamp; only read behind the CONNECTION gate.
    history.connectAttemptStartedAtMs = diagnostics.diagnosticElapsedClock()
    val opened = synchronized(target.whoopTargetLock) {
        if (!mayOpen(opening, lookupToken)) return@synchronized null
        val g = link.platformGatt(device, autoConnect) ?: return@synchronized null
        link.gatt = g
        link.closingGatt = null
        link.requestedDisconnect = null
        val address = g.device.address
        // The wizard keys new pairings as whoop-<MAC>. That key can identify an unpinned
        // startup connection before the coordinator has supplied its persisted address.
        if (expected.id != null && !address.isNullOrBlank() &&
            (address.equals(expected.address, ignoreCase = true) ||
                (expected.address == null && expected.id.equals("whoop-$address", ignoreCase = true)))
        ) {
            target.whoopTarget = opening.copy(link = BoundLinkOrigin(g, WhoopBleClient.SerialOrigin(expected.id, address)))
        }
        g
    } ?: run {
        linkEvent(LinkInput.Disconnected("open-failed"))
        return false
    }
    deviceCommands.revokedGatt = null
    operations.selectOwner(expected.id, device.address)
    link.gattOps = gattOpsFactory(opened)
    return true
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.connectPlatformGatt(device: BluetoothDevice, autoConnect: Boolean): BluetoothGatt? {
    // autoConnect=false → a fast, direct connect (CoreBluetooth central.connect default), used for
    // the scan-discovered first connect. autoConnect=true → the OS reconnects whenever the bonded
    // strap is reachable WITHOUT needing an advertisement (used by the dropout auto-reconnect, #61).
    // TRANSPORT_LE pins the connection to BLE on dual-mode devices.
    // The API 26 handler overload pins callbacks to the same looper as all GATT work and
    // records framework enqueue order before a due MTU timer can overtake a binder report.
    return device.connectGatt(context, autoConnect, decoder.gattCallback, BluetoothDevice.TRANSPORT_LE,
        BluetoothDevice.PHY_LE_1M_MASK, operations.callbackHandler)
}

/**
 * WHOOP-faithful connect lifecycle, run EXACTLY ONCE per connection after the bond ACK.
 * Port of the post-bond block in `BLEManager.didWriteValueFor`:
 *   hello → set RTC → stop the type-43 realtime flood → refresh data range.
 *
 * The heavy historical-offload / keep-alive / backfill timers from the Swift app are owned by
 * the data layer in the full Android port; this BLE client establishes the link and the live
 * stream. We DO stop the unprompted type-43 raw flood (SEND_R10_R11_REALTIME [0x00]) because it
 * eats BLE airtime, exactly as the Swift app does on connect.
 */
internal fun WhoopClientAssembly.runConnectHandshake() {
    send(CommandNumber.GET_HELLO_HARVARD)
    // One-shot firmware-version read for the Devices card. These are documented READ commands, not
    // firmware-load opcodes. Pick the family-appropriate one; a strap silently ignores the command
    // meant for the other generation. The response decodes to fw_harvard (4.0) / fw_version (5/MG)
    // in Framing.
    when (link.connectedFamily) {
        DeviceFamily.WHOOP4 -> send(CommandNumber.REPORT_VERSION_INFO)
        DeviceFamily.WHOOP5 -> send(CommandNumber.GET_HELLO)
    }
    sendSetClockBothForms()
    // GET_CLOCK's payload length is firmware-specific, exactly like SET_CLOCK's: newer firmware
    // answers the EMPTY form and ignores [0x00], while fw 41.17.x answers [0x00] and ignores the
    // empty form (#120). Send both — the strap answers whichever its firmware accepts.
    send(CommandNumber.GET_CLOCK, byteArrayOf())               // empty form (newer firmware)
    send(CommandNumber.GET_CLOCK, byteArrayOf(0))              // [0x00] form (fw 41.17.x, #120)
    send(CommandNumber.SEND_R10_R11_REALTIME, byteArrayOf(0))  // stop the type-43 realtime flood
    send(CommandNumber.GET_DATA_RANGE)                          // refresh stored range
    log("Connect handshake sent (hello/set-clock/get-clock/stop-raw/get-range)")

    // Historical offload: the type-47 store is the PRIMARY metric source. Kick it once on connect
    // (deferred so SET_CLOCK/GET_DATA_RANGE round-trip first, on a settled link — like the paced
    // Mac prototype), then re-offload every BACKFILL_INTERVAL_MS. Port of the didWriteValueFor
    // tail: asyncAfter(1.5s) { requestSync(.connect) } + startBackfillTimer().
    history.backfillStarted = true
    runOnThisLink(INITIAL_BACKFILL_DELAY_MS) { requestSync(BackfillTrigger.CONNECT) }
    startBackfillTimer()
    startKeepAlive()
    // WHOOP 4's broadcast mode is link/runtime state, so restore an opted-in mode after reconnect.
    // The second line is the 2026-11-15 other half: an OFF that could not go out when it was asked
    // for. Only ever re-asserting the ON is how a strap ends up broadcasting behind a switch that
    // reads off. Unconditional rather than an else: the two are expected never to coexist (an ON
    // clears the wish), but nothing enforces that, and a wish stranded behind an opt-in that came back
    // from a restore would sit unread for ever. The wish's own device-id check decides whether
    // anything is sent.
    // Arm realtime HR now if a screen already wants it (Live/Health Monitor opened before the bond
    // completed) OR the continuous-capture preference wants it — otherwise the stream would only
    // start at the next keep-alive tick (issue #18). Mark it armed so reconcileRealtime() tracks the
    // edge correctly (the strap forgot the toggle across the disconnect; reset() cleared realtimeArmed).
    // #927: RE-DERIVE the want at arm time (same reasoning as the 5/MG post-bond arm): a reconnect
    // outside the overnight window must not arm the stream from a stale precomputed [wantsRealtime].
    val realtimeWantNow = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
    livePersistence.wantsRealtime = realtimeWantNow
    if (realtimeWantNow && !livePersistence.realtimeArmed) { livePersistence.realtimeArmed = true; decoder.realtimeArmedThisLink = true; send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1)) }
}

/** #1865: a live HR sample arrived — restart the stall clock and re-arm the one-shot recovery. */
internal fun WhoopClientAssembly.noteLiveHr() {
    livePersistence.hrCccdRecovered = false
    livePersistence.lastLiveHrAtMs = diagnostics.diagnosticElapsedClock()
    livePersistence.realtimeReArmedSinceHr = false
}

/**
 * How long this family's live link may go silent before the app stops calling it healthy.
 *
 * Shared by the keep-alive's bounce decision and the Connect no-op below, deliberately: the no-op
 * says "a reconnect would achieve nothing", and the only honest measure of that is the same one the
 * watchdog uses to decide a reconnect IS needed. Two numbers here could disagree, and the way they
 * would fail is a Connect button that declines to act on a link the watchdog has already given up on.
 *
 * Note it measures ANY inbound data, not live HR — which is why #1865 needed its own clock: a strap
 * answering battery polls keeps this fuse from ever tripping while the HR stream is dead.
 */
internal fun WhoopClientAssembly.liveLinkStallFuseMs(): Long =
    if (link.connectedFamily == DeviceFamily.WHOOP5) KEEPALIVE_STALL_5MG_EMPTY_MS else KEEPALIVE_STALL_MS

/** (Re)start the 30s keep-alive. Called from the connect handshake; cancelled in [reset]. */
internal fun WhoopClientAssembly.startKeepAlive() {
    handler.removeCallbacks(livePersistence.keepAliveRunnable)
    livePersistence.keepAliveTick = 0
    livePersistence.lastDataAtMs = diagnostics.diagnosticElapsedClock()   // arm the watchdog from "now", not 1970
    // #1865: same reasoning for the HR clock — a fresh link has not missed anything yet, so the stall
    // check must not fire on the first tick just because no sample has landed in the first 30 seconds.
    livePersistence.lastLiveHrAtMs = diagnostics.diagnosticElapsedClock()
    livePersistence.realtimeReArmedSinceHr = false
    handler.postDelayed(livePersistence.keepAliveRunnable, KEEPALIVE_INTERVAL_MS)
}

internal fun WhoopClientAssembly.stopKeepAlive() {
    handler.removeCallbacks(livePersistence.keepAliveRunnable)
}

internal fun WhoopClientAssembly.missingPuffinChannel(): Boolean {
    val service = link.gatt?.getService(WHOOP5_SERVICE) ?: return false
    return WHOOP5_NOTIFY_CHARS.any { it !in commands.confirmedNotifyChars && service.getCharacteristic(it) != null }
}

/**
 * Keep the live stream alive (port of `BLEManager.keepAliveFire`). The WHOOP firmware lets the
 * realtime HR stream lapse if it isn't periodically re-armed, and a CCCD can silently drop — both
 * leave HR frozen on a stale value while the GATT link still says "connected", which is exactly
 * what people hit ("only a disconnect/reconnect un-sticks it"). Every 30s we:
 *   1. bounce the link if NOTHING has arrived for >120s (the automatic disconnect+reconnect), or
 *   2. re-subscribe if the stream just went quiet, re-arm realtime HR, and poll battery.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.keepAliveFire() {
    val s = projection._state.value
    if (!s.connected || !s.linkEstablished) return   // disconnected: stop the cadence (restarts on reconnect)

    // Live HR can remain healthy while a required Puffin channel is missing.
    if (link.connectedFamily == DeviceFamily.WHOOP5 && link.didBond && !history.backfilling &&
        (!link.connectHandshakeDone || missingPuffinChannel())) {
        when (linkController.cccdRecovery(commands.handshakeRecoveryAttempts)) {
            LinkCccdRecovery.REDRAIN -> {
                commands.handshakeRecoveryAttempts++
                log("WHOOP 5/MG: retrying missing notify channels (${commands.confirmedNotifyChars.size} confirmed)")
                link.gatt?.let { g ->
                    g.getService(WHOOP5_SERVICE)?.let { svc ->
                        for (u in WHOOP5_NOTIFY_CHARS) svc.getCharacteristic(u)?.let { ch ->
                            if (ch.uuid !in commands.confirmedNotifyChars && commands.cccdInFlightChar !== ch && ch !in commands.cccdQueue) {
                                commands.cccdRetriesByChar.remove(ch.uuid)
                                commands.cccdQueue.add(ch)
                            }
                        }
                    }
                    drainCccdQueue(g)
                }
            }
            LinkCccdRecovery.BOUNCE -> {
                commands.handshakeRecoveryAttempts++
                log("WHOOP 5/MG: notify subscriptions remain incomplete after retry; rebuilding the link")
                noteLocalTeardown("handshakeNeverCompleted")
                link.intentionalDisconnect = false
                handleDisconnect(BluetoothGatt.GATT_FAILURE)
                return
            }
            LinkCccdRecovery.GIVE_UP -> {
                if (commands.handshakeRecoveryAttempts == 2) {
                    commands.handshakeRecoveryAttempts++
                    log("WHOOP 5/MG: notify recovery exhausted; leaving the current link and live HR alone")
                }
            }
        }
    }

    val silentMs = diagnostics.diagnosticElapsedClock() - livePersistence.lastDataAtMs
    // Everything below is the LIVE-path keep-alive. During a historical offload the strap owns the
    // link and has its own 60s idle watchdog (backfillTimeoutRunnable), so we stay completely out
    // of the way — in particular we must NOT bounce, which would abandon the offload mid-session
    // and break the safe-trim cursor.
    if (!history.backfilling) {
        // #580 / #1414: live HR over the standard 0x2A37 profile keeps the link genuinely alive, but its
        // packets can lull for >120s when the wearer is at rest / off-wrist, so the old 120s rule
        // disconnected/rescanned a perfectly healthy 5/MG link every ~2 min (the thrash #580 fixed). That
        // lull is a FAMILY trait of the 5/MG HR profile, independent of whether history offload serves
        // data — #580 mistakenly gated the wide fuse on `historyEmpty`, so a 5/MG that DID serve history
        // still thrashed on the 120s fuse (#1414). Widen to the whole 5/MG family; WHOOP 4 keeps 120s.
        // (`historyEmpty` still gates the battery-backfill interval — a separate concern, left as-is.)
        val bounceFuse = liveLinkStallFuseMs()
        if (silentMs > bounceFuse) {
            // Nothing for the fuse window — the live stream/link stalled. Bounce it: the auto-rescan on
            // disconnect re-bonds and resumes streaming (the automatic version of the manual fix).
            if (linkController.snapshot.isStreaming) linkEvent(LinkInput.DataStalled)
            log("No data for ${silentMs / 1000}s — bouncing link to resume live stream")
            noteLocalTeardown("keepAliveStall")   // #1020
            link.intentionalDisconnect = false    // make sure the auto-reconnect fires
            // disconnect() throwing on a dead binder (#314) would crash from the keep-alive timer;
            // tear down directly so the bounce degrades to a clean disconnect.
            try {
                link.gatt?.disconnect()           // → handleDisconnect → reset() (cancels this) → reconnect
            } catch (t: Throwable) {
                log("keep-alive bounce: gatt.disconnect() threw ${t.javaClass.simpleName}; tearing down")
                teardownAfterGattFailure()
            }
        } else {
            // Silence degrades link liveness on either family. MG subscription recovery has its
            // own HR clock because successful battery reads also end a link-silence episode.
            if (silentMs > KEEPALIVE_QUIET_MS && !livePersistence.resubscribedSinceData) {
                if (linkController.snapshot.isStreaming) linkEvent(LinkInput.DataStalled)
                livePersistence.resubscribedSinceData = true
                if (link.connectedFamily == DeviceFamily.WHOOP4) enableLiveNotifications()
            }
            // #927: continuous capture can be overnight-only, which makes the want TIME-dependent;
            // nothing else re-evaluates it while the app just sits connected, so the keep-alive tick
            // re-derives it. A window-close tick DISARMS (TOGGLE 0 rides the reconciler's true→false
            // edge; Android never arms the R10/R11 flood, so the toggle is the whole stop). A
            // window-open tick re-arms on the false→true edge. Runs for BOTH families: send() routes
            // the 5/MG toggle with puffin framing. Mirrors the iOS keep-alive re-derivation.
            val captureWantNow = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
            if (livePersistence.wantsRealtime != captureWantNow && livePersistence.keepStreamForData && !livePersistence.screenWantsRealtime) {
                log(
                    if (captureWantNow) "Continuous HRV: overnight window opened; arming the realtime stream (#927)"
                    else "Continuous HRV: overnight window closed; realtime stream disarmed until tonight (#927)",
                )
            }
            val wasRealtimeArmed = livePersistence.realtimeArmed
            reconcileRealtime()   // recomputes wantsRealtime from the fresh predicate; toggles only on an edge
            // WHOOP 4.0 only: re-arm realtime HR so the firmware can't let it lapse (while the Live
            // screen wants it), and poll battery (~60s) — which also keeps the link warm. A 5/MG
            // strap rejects WHOOP4-framed commands, so we skip them and rely on re-subscribe + bounce.
            // Advance the tick for both families so the ~60s battery cadence also fires on 5/MG (it
            // previously incremented only inside the WHOOP 4 branch).
            livePersistence.keepAliveTick += 1
            // #2332: re-read link RSSI on the ODD tick (~60s), for BOTH families. Before this the only
            // reading came from the one-shot [RSSI_READ_DELAY_MS] read at connect, so a link that
            // degraded and died at the supervision timeout left a single number from its third second
            // and nothing about the drop — for the end status that literally says "went out of range".
            // A periodic read also gives the log a SLOPE rather than a point, which is what separates a
            // link that was always marginal from one that walked out of range.
            //
            // Odd phase, which keeps it off the same tick as the capture's phone-battery line and, on a
            // DISCHARGING strap, off the battery poll too. It does NOT guarantee a tick to itself, and
            // it is not meant to: [batteryPollDue] returns true on EVERY tick while charging, and the
            // WHOOP4 branch re-sends TOGGLE_REALTIME_HR every tick whenever the Live screen wants it.
            // Sharing is harmless — Android runs one GATT op at a time, so a read that loses the slot
            // just produces no line this minute, which is why nothing here retries or reports.
            // safeGatt for the #314 dead-binder case, matching the connect-time read: a signal reading
            // must never be able to tear the link down.
            val rssiDiagnosticOrLive = livePersistence.screenWantsRealtime ||
                strapLog.captureLogWriter != null ||
                decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)
            if (rssiPollDue(livePersistence.keepAliveTick, rssiDiagnosticOrLive)) {
                readLinkRssi()
            }
            // #1121: ONLY while a detailed capture is running (zero work otherwise — one volatile read):
            // sample the PHONE battery on the same ~60s cadence as the strap poll, so the capture carries
            // a phone-battery curve on the offload/connection timeline ("phone dropped N% across this
            // offload"), and flush the rolling file this tick so a sparse idle tail survives an abrupt
            // kill. The strap `[battery]` line is the strap's SoC; this is the phone's. PII-free.
            if (strapLog.captureLogWriter != null) {
                if (livePersistence.keepAliveTick % 2 == 0) phoneBatteryLine()?.let { log(it) }
                flushCaptureLog()
            }
            if (link.connectedFamily == DeviceFamily.WHOOP4) {
                if (livePersistence.wantsRealtime && wasRealtimeArmed) { livePersistence.realtimeArmed = true; decoder.realtimeArmedThisLink = true; send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1)) }
                // #battery: ~60 s normally, ~30 s while charging (see [batteryPollDue]).
                if (batteryPollDue(livePersistence.keepAliveTick, s.charging == true)) send(CommandNumber.GET_BATTERY_LEVEL)
            } else if (link.connectedFamily == DeviceFamily.WHOOP5) {
                // NO pack poll here (#1948). This used to send GET_BATTERY_PACK_INFO on the same
                // cadence as the gauge, with a comment saying the pack "rides the SAME cadence".
                // It never did: the 5/MG send allowlist admits opcode 151 ONLY while a user-initiated
                // probe is in flight, so every one of these was refused before it left the app. A
                // capture caught 40 of them in 40 minutes, one wasted call and one skip line a minute.
                //
                // Nothing is lost by not asking. The pack's charge arrives on the pushed pack-info
                // event (109), which since #1945 is its only writer, and the STRAP's own percent comes
                // from the 0x2A19 read below, not from a command. The probe path is untouched, and
                // remains how the hardware question ("does a 5/MG answer 151 at all?") gets asked.
                // #1865: re-arm a LAPSED realtime stream. The WHOOP4 branch above re-sends
                // TOGGLE_REALTIME_HR every tick precisely because "the firmware lets the realtime HR
                // stream lapse if it isn't re-armed" — a 5/MG got none of that, on the reasoning that it
                // "rejects WHOOP4-framed commands". That premise no longer holds for this command:
                // `reconcileRealtime` above sends the toggle to BOTH families because send() routes the
                // 5/MG one with puffin framing.
                //
                // Nothing else recovers it. reconcileRealtime is edge-triggered, so while we believe the
                // stream is armed it sends nothing; the one-shot re-subscribe fixes a dropped CCCD, not a
                // lapsed stream; and the stall bounce keys on [lastDataAtMs], which battery polls and
                // history offload keep fresh. Reported exactly that way: bonded, worn, "history synced
                // just now", and no bpm — every other signal healthy, which is what kept the one path
                // that could have helped from firing.
                //
                // Gated on an HR-SPECIFIC stall rather than sent every tick: a healthy 5/MG stream costs
                // nothing, and the 0x2A37 profile legitimately lulls at rest (why #1414 widened the bounce
                // fuse to 10 min), so the threshold sits well past a normal lull. One re-arm per stall
                // episode, cleared when a sample lands.
                val hrSilentMs = diagnostics.diagnosticElapsedClock() - livePersistence.lastLiveHrAtMs
                if (hrSilentMs > REALTIME_HR_STALL_MS && !livePersistence.hrCccdRecovered) {
                    recoverStandardHrCccd()
                }
                if (s.encryptedBond && wasRealtimeArmed && shouldReArmLapsedRealtime(
                        wantsRealtime = livePersistence.wantsRealtime,
                        realtimeArmed = livePersistence.realtimeArmed,
                        reArmedSinceHr = livePersistence.realtimeReArmedSinceHr,
                        hrSilentMs = hrSilentMs,
                    )
                ) {
                    livePersistence.realtimeReArmedSinceHr = true
                    log("No live HR for ${hrSilentMs / 1000}s while armed — re-arming the 5/MG realtime stream (#1865)")
                    send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
                }
                // 5/MG battery comes only from a 0x2A19 read when pushed BATTERY_LEVEL(3) events
                // aren't arriving, so keep a throttled fallback poll here (15 min discharging / 3 min
                // charging; skipped while a pushed BATTERY_LEVEL(3) landed within that window).
                // Connect-time one-shot and manual refresh remain immediate.
                if (whoop5BatteryPollDue(
                        tick = livePersistence.keepAliveTick,
                        charging = s.charging == true,
                        nowElapsedMs = diagnostics.diagnosticElapsedClock(),
                        lastBatteryEventAtMs = link.lastBatteryEventAtMs,
                    )
                ) {
                    refreshBattery()
                }
            }
        }
    }

    // Always re-arm the cadence. After a bounce the pending disconnect cancels this via reset(); a
    // tick that fires while disconnected returns early above — so the keep-alive is never orphaned.
    handler.postDelayed(livePersistence.keepAliveRunnable, KEEPALIVE_INTERVAL_MS)
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.recoverStandardHrCccd() {
    val link = link.gatt ?: return
    val hr = link.getService(HEART_RATE_SERVICE)?.getCharacteristic(HEART_RATE_CHAR) ?: return
    if (hr.getDescriptor(CCCD) == null) return
    if (livePersistence.hrCccdRecovered || commands.cccdInFlightChar?.uuid == hr.uuid || commands.cccdQueue.any { it.uuid == hr.uuid }) return
    livePersistence.hrCccdRecovered = true
    commands.cccdQueue.add(hr)
    drainCccdQueue(link)
}

/**
 * Re-enable notifications on the live characteristics — recovers a CCCD subscription the stack
 * silently dropped. [drainCccdQueue] writes them one at a time; draining to empty is a no-op for
 * [startSession] (sessionStarted is already true), so this never re-fires the bond/hello.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.enableLiveNotifications() {
    val g = link.gatt ?: return
    g.getService(WHOOP4_SERVICE)?.let { svc ->
        svc.getCharacteristic(CMD_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
        svc.getCharacteristic(EVENT_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
        svc.getCharacteristic(DATA_NOTIFY_CHAR)?.let { commands.cccdQueue.add(it) }
    }
    g.getService(HEART_RATE_SERVICE)?.getCharacteristic(HEART_RATE_CHAR)?.let { commands.cccdQueue.add(it) }
    g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_CHAR)?.let { commands.cccdQueue.add(it) }
    drainCccdQueue(g)
}

/**
 * The Live screen wants realtime HR. Records the screen want and reconciles. Port of
 * `BLEManager.startRealtime`.
 */
internal fun WhoopClientAssembly.startRealtime() {
    livePersistence.screenWantsRealtime = true
    reconcileRealtime()
}

/** The Live screen no longer needs realtime HR; clear its want and reconcile. The stream stays armed
 *  if the continuous-capture preference ([keepStreamForData]) still wants it. Port of
 *  `BLEManager.stopRealtime`. */
internal fun WhoopClientAssembly.stopRealtime() {
    livePersistence.screenWantsRealtime = false
    reconcileRealtime()
}

/** The "Continuous HRV capture" preference flipped: hold the realtime stream open with no Live screen
 *  visible (true) or release it (false), then reconcile. Wired from [com.noop.ui.AppViewModel] and
 *  gated there on the background-connection preference. Mirrors the Swift `setKeepRealtimeForData`.
 *  #927: also called with the UNCHANGED preference when "overnight only" flips, purely to re-run the
 *  reconciler with the fresh window gate. */
internal fun WhoopClientAssembly.setKeepStreamForData(keep: Boolean) {
    livePersistence.keepStreamForData = keep
    reconcileRealtime()
}

/** #927: the continuous-capture side of the realtime want, window-gated. True while the "Continuous
 *  HRV capture" preference wants the stream held open AND, when "overnight only" is on, the local
 *  wall clock sits inside the nightly window (the reused quiet-hours window, 22:00 → 07:00 by
 *  default). RE-DERIVED at every arm site (reconcile / keep-alive tick / post-bond arm) instead of
 *  precomputed, so a reconnect outside the window can never arm the stream from a stale value.
 *  Mirrors the Swift `continuousCaptureWantsNow`. */
internal fun WhoopClientAssembly.continuousCaptureWantsNow(): Boolean {
    if (!livePersistence.keepStreamForData) return false
    // #477: optional power-saving pause — while power saving is ACTIVE (battery ≤ threshold or Battery
    // Saver, discharging), release the held-open continuous-capture stream (its own toggle, default
    // off). Battery-%-aware like the offload/defer levers, via the shared idleThrottleActive gate. The
    // realtime stream is one of the larger drains; a Live screen still arms it on demand
    // (screenWantsRealtime is checked separately in reconcileRealtime), so this only drops the
    // BACKGROUND capture the user opted into. Re-arms automatically once off power save.
    if (deviceCommands.pauseCaptureBatteryPct > 0) {
        val (batteryPct, charging) = batteryPctAndCharging()
        if (idleThrottleActive(batteryPct, charging, deviceCommands.pauseCaptureBatteryPct)) return false
    }
    val cal = java.util.Calendar.getInstance()
    val minuteOfDay = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    return continuousHrvStreamWanted(
        continuousHrv = true,
        overnightOnly = NoopPrefs.continuousHrvOvernight(context),
        minuteOfDay = minuteOfDay,
        startMin = NotifPrefs.getInt(context, NotifPrefs.QUIET_START, 22 * 60),
        endMin = NotifPrefs.getInt(context, NotifPrefs.QUIET_END, 7 * 60),
    )
}

/**
 * Single reconciler for the realtime-HR stream. The stream should be armed while EITHER a screen
 * wants it ([screenWantsRealtime]) OR the continuous-capture preference wants it ([keepStreamForData],
 * window-gated by #927 overnight-only via [continuousCaptureWantsNow]).
 * We arm (TOGGLE_REALTIME_HR 1) / disarm (TOGGLE_REALTIME_HR 0) ONLY on the false↔true edge of that
 * derived want — so a Live screen closing while the preference still wants it does NOT disarm, and
 * turning the preference off with no screen open DOES disarm. The toggle only reaches the strap once
 * it's a WHOOP4 (custom channels are open immediately) or a bonded 5/MG (puffin framing); otherwise
 * the want is remembered and the post-bond branch arms it. Port of `BLEManager.reconcileRealtime`.
 */
internal fun WhoopClientAssembly.reconcileRealtime() {
    // Confine to the injected BLE looper, exactly like [drainWriteQueue]/[drainCccdQueue].
    // Deferred re-run re-derives `want` from fresh flags so it reconciles against the latest state.
    if (Looper.myLooper() != handler.looper) {
        handler.post { reconcileRealtime() }
        return
    }
    val want = livePersistence.screenWantsRealtime || continuousCaptureWantsNow()
    livePersistence.wantsRealtime = want   // the keep-alive + post-bond arm-on-connect read this derived value
    if (want == livePersistence.realtimeArmed) return                          // no edge — nothing to send
    if (link.gatt == null || capture.cmdCharacteristic == null) return    // don't latch an edge send() would drop
    // WHOOP 4's confirmed bond owns the first post-discovery arm; don't contend with the bond write.
    if (link.connectedFamily == DeviceFamily.WHOOP4) {
        if (!link.didBond) return
    } else if (!projection._state.value.encryptedBond) return
    livePersistence.realtimeArmed = want
    if (want) decoder.realtimeArmedThisLink = true   // #1809: latch the per-link fact
    // Both families arm/disarm via TOGGLE_REALTIME_HR; send() frames it correctly per family (puffin
    // for 5/MG). A screen re-entry blanks its own smoothing window in the view-model, not here.
    send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(if (want) 1.toByte() else 0.toByte()))
    refreshConnectionPriority()   // #477: live-HR on → HIGH, off → back to idle. No-op unless enabled.
}

/**
 * Run a raw GATT operation, swallowing the dead-binder exceptions that escape `BluetoothGatt`
 * once the OS Bluetooth radio is turned off mid-link, and route into full teardown if one fires.
 *
 * The bug (#314, Pixel 7): turning Bluetooth off doesn't disconnect NOOP's `BluetoothGatt`; the
 * next write hits a dead binder and `writeCharacteristic` throws `android.os.DeadObjectException`
 * (an unchecked `RuntimeException`) — which the GATT layer never declared, so nothing caught it
 * and the app crashed on the next buzz/sync. We also see `IllegalStateException` (adapter off) and
 * `SecurityException` (permission revoked) from the same calls. On ANY of these the link is gone:
 * tear down so the UI flips to disconnected instead of crashing.
 *
 * @return the block's boolean (stack-accepted) on success, or `false` if the binder was dead — a
 *   `false` lets callers run their normal "rejected by stack" path, which after teardown is inert
 *   (the queues are cleared and `gatt` is null, so the recursive re-drain immediately no-ops).
 */
internal fun WhoopClientAssembly.safeGatt(reason: String, replacingClosedLink: Boolean = false, block: () -> Boolean): Boolean =
    try {
        block()
    } catch (t: Throwable) {
        // DeadObjectException / IllegalStateException / SecurityException all mean the link is
        // unusable. Catching Throwable here is deliberate: any GATT call that throws AT ALL once
        // the binder is dead must not crash the app — there's no recovery, only teardown. The
        // policy (always tear down) is single-sourced in shouldTeardownOnGattThrow so it's testable.
        if (shouldTeardownOnGattThrow(t)) {
            log("GATT op '$reason' failed (${t.javaClass.simpleName}); tearing down link")
            noteLocalTeardown("gattThrow:$reason")   // #1020
            // The disconnect handler already closed the old GATT and owns the recovery decision.
            // Before publication there is no replacement handle for a second teardown to release.
            if (!replacingClosedLink || link.gatt != null) teardownAfterGattFailure()
        }
        false
    }

/**
 * Full teardown after a raw GATT call threw because the binder died (#314). Mirrors the
 * intentional-disconnect teardown but is reached from the catch path, so it must do everything
 * [handleDisconnect]+[reset] do AND cancel the two BUSY-retry kicks — a still-pending
 * [pendingRetryRunnable]/[drainCccdRetryRunnable] would otherwise fire after the link is dead
 * and re-enter the dead write, throwing again. Marks the disconnect intentional so no auto-rescan
 * loops against a powered-off radio (the adapter.isEnabled gate already suppresses connect, but
 * suppressing the rescan keeps the log clean and avoids a tight retry loop).
 */
internal fun WhoopClientAssembly.teardownAfterGattFailure() {
    // Cancel any scheduled BUSY-retry kicks BEFORE handleDisconnect/reset clears the queues, so a
    // retry can't re-enter drainWriteQueue/drainCccdQueue against the dead binder.
    invalidatePendingRetryTimer()
    handler.removeCallbacks(commands.drainCccdRetryRunnable)
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    link.intentionalDisconnect = true   // don't auto-rescan against a dead/off radio
    // reset() (inside handleDisconnect) clears writeInFlight + the write/cccd queues + pendingRetry
    // and cancels the keep-alive/backfill timers; handleDisconnect publishes connected=false and
    // closes + nulls gatt. Also drop the GattOps wrapper so a late call can't reach the dead gatt.
    handleDisconnect(BluetoothGatt.GATT_FAILURE)
    link.gattOps = null
}

/**
 * Ask Android to delete this device's pairing. Reflection because `removeBond()` is not public API;
 * a throw or a `false` is a REFUSAL, not a crash, and the caller reports which happened.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.removeOsBond(device: BluetoothDevice): Boolean = runCatching {
    device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
}.getOrDefault(false)

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.handleDisconnect(status: Int) {
    // A requested disconnect invalidated this handle synchronously. Its eventual teardown
    // must not cancel a fresh Connect issued while the old handle was closing.
    val captureTarget = synchronized(target.whoopTargetLock) {
        val request = link.requestedDisconnect?.takeIf { it.gatt === link.gatt }
        if (request != null) cancelDirectAttachLookup(request.lookupToken) else invalidateSerialLink()
        link.requestedDisconnect = null
        // Remove owns this terminal event. A later release also invalidates the captured target
        // before openGatt can claim a new generation for it.
        if (request?.releaseGeneration == target.connectAttemptGeneration) null else target.whoopTarget
    }
    // MG-F02: keep RUNNING / STOP_PENDING persisted across disconnect so Stop stays offered on reconnect.
    handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
    cancelR22EnableBurst()
    clearMgConfigReadBackCache()
    val persistedEcgLifecycle = probes.ecgCaptureStopLatch.onDisconnected(deviceId)
    projection._ecgCaptureLifecycleState.value = persistedEcgLifecycle
    if (persistedEcgLifecycle.mayBeRunning) {
        log("ECG probe: link disconnected while ${persistedEcgLifecycle.wireName} — keeping persisted latch so Stop stays offered on reconnect")
    }
    finalizeDiagnosticLinkSession(status)
    // ALWAYS-ON, and deliberately before every guard below. A link ending is rare-event evidence,
    // which the house rule keeps out of the Test Centre gate precisely because it is what is missing
    // when someone reports a problem without one enabled. It was missing anyway: the rich epitaph
    // below is wrapped in `linkUpSinceMs?.let`, and this method clears that field, so a second pass
    // for the same drop emits NOTHING. A field export with the Connection domain ON carried three
    // connects, three reconnects and not one line saying a link had ended or why. The question "what
    // dropped the connection" was unanswerable from a log that had been asked for specifically to
    // answer it.
    //
    // Counts only: the GATT status, whether we asked for it, and whether a link had been up. No
    // traffic figures here, because those are what the epitaph guard exists to avoid fabricating for
    // a link that never existed.
    log(
        "link down: ended=" + (if (link.intentionalDisconnect) "intentional" else "status=$status") +
            " " + disconnectStatusLabel(status) + " hadLink=" + (history.linkUpSinceMs != null),
    )
    val helloWasUnacked = link.clientHelloWriteAtMs != null
    // #1635: a CLIENT_HELLO that was accepted by the stack and never completed leaves no trace at
    // all - the dominant shape in the field capture (14 of 16). Say so before the state is reset.
    link.msSinceClientHello?.let { elapsed ->
        log(clientHelloOutcomeLine(false, null, elapsed, null))
        link.clientHelloWriteAtMs = null
    }

    // #1635: and count it as a refusal so the give-up can latch. Only when the status is NOT an auth
    // rejection - those already reach noteBondRefusalForPairingHint from onCharacteristicWrite, and
    // counting the same cycle twice would trip the give-up at half the intended streak.
    if (helloWasUnacked && !isInsufficientAuthStatus(status)) {
        noteBondRefusalForPairingHint(status, link.lastDeviceAddress, helloUnacked = true)
    }

    // #1151: flush any pending frame-timing window so the frames right before this drop are recorded
    // (not stranded), and the next connection starts a fresh window rather than spanning the gap. No-op
    // when capture is off. Do it BEFORE the connect-down line so the summary reads before the drop.
    flushFrameTimingSummary()
    // Snapshot the hold time and clear it IMMEDIATELY: every drop log below reads the snapshot, and a
    // stale `linkUpSinceMs` surviving into the next drop would report a hold time for a link that never
    // reached STATE_CONNECTED — the diagnostic would then invent exactly the evidence it exists to find.
    // #1809: the epitaph reads linkUpSinceMs BEFORE the snapshot below clears it, and realtimeArmed
    // before the state reset further down. Twin of the Apple disconnect epitaph: it answers "did the
    // strap send anything on this link", which no strap log could previously state as a measurement.
    // Only for a link that actually reached STATE_CONNECTED. handleDisconnect also runs for a FAILED
    // connect attempt and for the radio-off teardown, where linkUpSinceMs is null and the counters
    // still hold the PREVIOUS link's traffic - emitting there would report "the strap sent NOTHING on
    // this link" about a link that never existed, fabricating the very symptom #1809 is about. Same
    // hazard the hold-time snapshot below already guards.
    history.linkUpSinceMs?.let { since ->
        // #2332: ONE read of the stash, not two. [lastRssiDbm] is written from the GATT callback
        // (a binder thread) and read here, so taking the value and its timestamp as separate volatile
        // reads would let a reading land between them and pair a value with the wrong age - which is
        // exactly what the field's doc promises cannot happen. Snapshot the value, then derive the age
        // from it, so the pair the epitaph prints is always one reading. Read BEFORE the clear below,
        // for the same reason `since` is: the age is measured against THIS drop, and a null value
        // yields a null age, so a link that ended before any read prints "never read" rather than an
        // invented number.
        val rssiAtDrop = history.lastRssiDbm
        val rssiAgeAtDrop = rssiAtDrop?.let { diagnostics.diagnosticElapsedClock() - history.lastRssiAtMs }
        log(ConnectionReadout.linkEpitaph(
            upMillis = diagnostics.diagnosticElapsedClock() - since,
            inboundFrames = decoder.inboundFrames, inboundBytes = decoder.inboundBytes,
            cmdChannelFrames = decoder.cmdChannelFrames, realtimeArmed = decoder.realtimeArmedThisLink,
            rssiDbm = rssiAtDrop,
            rssiAgeMillis = rssiAgeAtDrop,
            rssiReads = history.rssiReads, rssiWorstDbm = history.rssiWorstDbm, rssiSumDbm = history.rssiSumDbm,
            // #1820 parity: Apple's epitaph reports "intentional" for a deliberate teardown rather
            // than an error code, and a field log showed Android printing "ended=status=0" for the
            // same event. Two reports of the same drop should not read differently. The flag is set
            // before handleDisconnect runs and is not reassigned above, so it is valid here.
            ended = if (link.intentionalDisconnect) "intentional" else "status=$status",
        ))
        // #1635: what the DATABASE gained from the LIVE streams, beside what the radio carried. An
        // unbonded 5/MG keeps the epitaph looking healthy — hundreds of inbound frames — while every
        // bond-gated stream banks nothing, and that split is invisible in a single export. Live only:
        // the offload persists through `Backfiller` and has its own accounting, so folding it in here
        // would be double-counted in one direction and, worse, its ABSENCE reads as a fault.
        // Guarded by the SAME `linkUpSinceMs` as the epitaph: on a failed connect attempt the counters
        // hold the previous link's tally, and reporting them would describe a link that never existed.
        log(ConnectionReadout.linkBankedSummary(
            liveHr = decoder.liveHr.get(), liveRr = decoder.liveRr.get(), offloadChunks = decoder.offloadChunks.get(),
            offloadHr = decoder.offloadHr.get(), offloadRr = decoder.offloadRr.get(),
            offloadGravity = decoder.offloadGravity.get(), offloadResp = decoder.offloadResp.get(),
            offloadSkinTemp = decoder.offloadSkinTemp.get(), offloadSpo2 = decoder.offloadSpo2.get(),
            offloadSteps = decoder.offloadSteps.get(),
        ), com.noop.testcentre.TestDomain.CONNECTION)
        // Frames this link REJECTED, per reason. A per-connection readout, so it sits behind the
        // Test Centre's Connection domain (D3) — a resync after a lost notification rejects frames
        // routinely and always did, and that number is explicitly NOT the signal to act on. The one
        // that is (payload CRC32 verified, envelope not) announces itself when it happens, whether
        // or not any test mode is on. Silent when the link rejected nothing.
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            decoder.rejectTally.summaryLine()?.let { log(it, com.noop.testcentre.TestDomain.CONNECTION) }
        }
    }
    // Clear the tally with the link, so a second teardown for the same drop cannot re-report it.
    decoder.inboundFrames = 0; decoder.inboundBytes = 0; decoder.cmdChannelFrames = 0
    decoder.consoleLogPacketsThisLink = 0
    history.rssiReads = 0; history.rssiWorstDbm = null; history.rssiSumDbm = 0
    decoder.rejectTally.reset(); decoder.loggedRejectReasons.clear()
    decoder.liveHr.set(0); decoder.liveRr.set(0); decoder.offloadHr.set(0); decoder.offloadRr.set(0)
    decoder.offloadGravity.set(0); decoder.offloadResp.set(0); decoder.offloadSkinTemp.set(0)
    decoder.offloadSpo2.set(0); decoder.offloadSteps.set(0); decoder.offloadChunks.set(0)

    val heldSuffix = heldForLogSuffix()
    history.linkUpSinceMs = null
    // #2332: scoped to the link, so it dies with it. Leaving it set would hand the NEXT link's epitaph
    // a reading taken on this one.
    history.lastRssiDbm = null
    history.lastRssiAtMs = 0L
    // Connection test mode: capture whether THIS attempt ever reached STATE_CONNECTED before the
    // state copy below clears `connected`. Android delivers BOTH a post-connect involuntary drop AND a
    // connect attempt that never reached connected through this one onConnectionStateChange(DISCONNECTED)
    // seam, so `connected` here is the only signal that splits them. wasConnected == true => an
    // involuntary drop (macOS didDisconnectPeripheral, the plain `reconnect` line); false => a failed
    // connect that never came up (macOS didFailToConnect, the `failedConnect` variant). Read once.
    val wasConnected = projection._state.value.connected
    // Capture BEFORE reset() wipes didBond: a bonded fast-path connect that dropped without ever
    // reaching a session means the OS bond is stale — fall back to a scan so a new/re-paired
    // strap can still be found (and "No WHOOP strap found" guidance still appears). (#78 fork)
    val staleDirectBond = link.bondedDirectAttempt && !link.didBond
    link.bondedDirectAttempt = false

    // #617 bond-loop detection: read the bond timestamp before it's cleared below. The bond-loop
    // tell is a CONNECTION TIMEOUT that lands within seconds of a genuine bond — bond -> drop -> rescan
    // -> bond -> drop, forever. We require the stack to classify the drop as GATT_CONN_TIMEOUT (the twin
    // of iOS CBError.connectionTimeout), not merely any non-zero status, so a one-off radio blip or a
    // different failure doesn't get mistaken for the loop. Once it trips, surface the EXISTING re-pair
    // guide (the same forget-and-re-pair steps the stale-bond path shows) rather than letting the link
    // loop silently and drain the battery.
    val bondedAtSnapshot = history.bondedAtMs
    val msSinceBond = bondedAtSnapshot?.let { diagnostics.diagnosticElapsedClock() - it }
    val connTimedOut = status == GATT_CONN_TIMEOUT && !link.intentionalDisconnect
    if (history.postBondLoop.connectionEnded(
            wasBonded = bondedAtSnapshot != null,
            msSinceBond = msSinceBond,
            timedOut = connTimedOut,
        )
    ) {
        log("Bond-loop (#617): ${history.postBondLoop.consecutiveBondTimeouts} bond-then-timeout cycles — surfacing the re-pair guide and pausing auto-reconnect")
        // #844 — the loop is bond → drop → rescan → bond → drop, forever, draining the battery. Surfacing
        // the guide alone left the involuntary-drop rescan running. Pause auto-reconnect too (the disconnect
        // rescan already skips while this is set); a user Connect or a genuine bond re-arms it. We do NOT
        // touch the bond/parse path — the bond is real; the stale OS pairing is the problem. Mirrors the
        // Swift BLEManager #844 fix.
        linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
        standingConnectWhilePausedIfDue()
        if (projection._state.value.reconnectGuide == null) {
            projection._state.update { it.copy(
                reconnectGuide = """
                Your strap keeps connecting and then dropping a second later. This is almost always a stale Bluetooth pairing - usually after a WHOOP firmware update, or the official WHOOP app holding the strap. NOOP works fine once it's re-paired:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and tap Connect.
                """.trimIndent()
            ) }
        }
    }
    history.bondedAtMs = null   // cleared after the bond-loop detector above read it (#617)

    // #982: the OTHER unbounded loop — a strap that connects + subscribes but never bonds, then
    // self-drops (status 0) BEFORE the escalating bond watchdog fires, advances neither give-up counter
    // ([onBondWatchdog] only counts its own localTerminate bounce; #617 needs a genuine bond + a
    // GATT_CONN_TIMEOUT). Feed THIS drop into the SAME #971 give-up counter so the loop is bounded and
    // hands off to the identical re-pair guide + paused auto-reconnect. `didBond` is still valid here
    // ([reset] clears it below); [shouldCountNeverBondedSelfDrop] excludes our own localTerminate bounce
    // to avoid double-counting a cycle. recordBounce (short-circuited off the gate) increments the
    // shared streak and returns true only on the bounce that first crosses the give-up threshold. It
    // is passed attributable=true because this path fires only where the hello actually went out.
    if (shouldCountNeverBondedSelfDrop(
            wasConnected = wasConnected,
            didBond = link.didBond,
            intentionalDisconnect = link.intentionalDisconnect,
            staleDirectBond = staleDirectBond,
            status = status,
            alreadyPausedForBondLoop = link.autoReconnectPausedForBondLoop,
            // The question is whether the hello was ACTUALLY withheld on this link, not whether the
            // latch is set. With the #1635 override in force the latch stays set while we send the
            // hello anyway, and treating that as withheld would disable the give-up for exactly the
            // case that needs it, leaving an unbounded hello-drop-reconnect loop with nothing to stop
            // it. But a SPENT override withholds the hello for real, so this must ask
            // [helloOverrideActive] rather than the raw pref — mirroring the `helloOverride` that
            // decided whether to send. Reading the pref alone kept the detector counting after the
            // hellos had stopped, and would have paused auto-reconnect and raised the stale-pairing
            // guide over a cause that never happened.
            helloSuppressed = runCatching {
                com.noop.prefs.NoopPrefs.helloSuppressed(context, link.lastDeviceAddress) &&
                    !helloOverrideActive(
                        PuffinExperiment.from(context).helloDespiteBondRefusal,
                        captureArchive.helloOverrideAttempts,
                    )
            }.getOrDefault(false),
        // attributable: [shouldCountNeverBondedSelfDrop] fires only where the hello was actually
        // sent, so the command channel existed and this drop IS evidence about bonding.
        ) && linkController.recordBondBounce(attributable = true)
    ) {
        log("Strap connects and subscribes but never finishes pairing, then self-drops before the bond watchdog fires (${linkController.bondConsecutiveBounces} cycles) " +
            bondWatchdogContext() + " — pausing auto-reconnect and surfacing the re-pair guide (#982/#971)")
        linkEvent(LinkInput.Pause(diagnostics.diagnosticElapsedClock()))
        standingConnectWhilePausedIfDue()
        if (projection._state.value.reconnectGuide == null) {
            // #1997: the pause is right either way, it stops both batteries draining on a loop. What
            // was wrong is blaming the strap. When the MTU exchange was refused and nothing arrived,
            // the phone is holding a connection the strap is not on, and re-pairing cannot change
            // that: the reporter had been doing it several times a day on this guide's advice.
            // Read the OS signal ONCE: isStrapAclHeld is a binder call, and the diagnostic and the
            // guide must agree about what was observed anyway.
            val aclHeldNow = link.lastDeviceAddress?.let { isStrapAclHeld(it) } == true
            // Say what the choice turned on, so a shared log can tell whether the held-link branch
            // fired or was simply never reachable in the field.
            val heldLink = heldLinkWithoutTraffic(aclHeldNow, decoder.inboundFrames)
            log(BondRefusalGiveUp.heldLinkDiagLine(aclHeldNow, decoder.inboundFrames, heldLink))
            val guide = BondRefusalGiveUp.reconnectGuideFor(heldLink)
            projection._state.update { it.copy(reconnectGuide = guide) }
        }
    }

    // Status 147 (0x93): the connection was never ESTABLISHED — the strap advertised, connectGatt went
    // out, and the stack gave up ~30s later with no answer. No link ever came up, so none of the
    // bond/pairing detectors above can see this failure, and the reconnect loop otherwise retries
    // silently forever ("Searching…" with no explanation). Two consecutive establishment timeouts
    // (~a minute of a nearby strap refusing to answer) is the wedged-radio signature: surface honest
    // recovery guidance (charge-kick the strap / toggle Bluetooth / restart the phone — deliberately
    // NOT the re-pair steps, which don't fix this and cost the user a needless unpair). Re-asserted on
    // every over-threshold timeout, because a user Connect overwrites statusNote with "Searching…".
    // The backoff reconnect keeps running unchanged — 147 can self-heal, so we inform, never pause.
    if (!wasConnected && !link.intentionalDisconnect &&
        history.establishTimeout.recordFailedConnect(status == GATT_CONN_ESTABLISH_TIMEOUT)
    ) {
        log("Strap is advertising but not answering connection requests " +
            "(${history.establishTimeout.consecutiveTimeouts} establishment timeouts, status=147) — " +
            "surfacing the charge-kick/radio-restart guidance")
        projection._state.update { it.copy(
            statusNote = ESTABLISH_TIMEOUT_HINT_TEXT,
            reconnectGuide = it.reconnectGuide ?: """
            NOOP can see your strap, but it isn't answering connection requests, so every attempt times out. This usually means the strap's Bluetooth has locked up - it's not a pairing problem, so re-pairing won't help. To recover:

            1. Put the strap on its charger for a minute or two, then take it off.
            2. Turn your phone's Bluetooth off and on.
            3. If it still won't connect, restart your phone.
            4. Come back here and tap Connect.

            Your data is safe - the strap keeps recording to its own memory while disconnected.
            """.trimIndent(),
        ) }
    }

    // Persist anything buffered before tearing down (port of the collector.flush() +
    // flushStandardHR() calls in didDisconnectPeripheral). Runs on the IO scope.
    ioScope.launch { flushLive(); flushStandardHr() }

    // Reset all per-connection state and clear UI flags (incl. the syncing pill — a dropped link
    // mid-offload must not leave "Syncing strap history…" stuck on, #77). clearedBiometrics() also
    // blanks HR / R-R / the rolling buffer so a stale heart rate or R-R strip can't outlive the link
    // (parity with macOS LiveState.clearBiometrics — PR#191; the Android client previously cleared
    // `charging` but left heartRate/rr stale).
    // atomic update: LiveState is written from multiple threads (binder/main/IO).
    projection._state.update { it.clearedBiometrics().copy(
        connected = false, bonded = false, encryptedBond = false, hrLinked = false,
        backfilling = false, syncChunksThisSession = 0,
        historyPendingSync = false,   // #1164: a stale "pending" must not outlive the link
        charging = null,        // a stale charging flag must not outlive the link
        strapFirmware = null,   // nor stale firmware/layout versions
        historyLayoutVersion = null,
        pagesBehindAtConnect = null,
        backlogAtConnect = null,
    ) }
    // Multi-WHOOP: the link is down — clear the published connected address so SourceCoordinator's
    // adoption sink can't re-fire on a stale strap id (twin of macOS clearing connectedPeripheralUUID).
    probes._connectedPeripheralAddress.value = null
    // #761 / #103 / #174 / #2338 (SM-02): clear any active probe AND disarm the write-arming
    // gate on disconnect (actor-confined; probeState & writeArmingGate are @Volatile immutable snapshots).
    val probeCleanup = BleProbeStateMachine.onDisconnect(probes.probeState).also { cleaned ->
        probes.probeState = cleaned.nextState
        probes.writeArmingGate = WriteArmingGate.disarm()
        probes.queuedRenameArmToken = null
    }
    probes._featureFlagProbe.value = null
    probes._deviceConfigProbe.value = null
    // #174: a disable run interrupted mid-plan is RENDERED rather than dropped — unlike the read-only
    // probes it has already written to the strap, so the user must be told how far it got and which
    // keys are still set. This publishes the partial report and re-closes the 128 allowlist.
    if (probeCleanup.abandonedProbe is ActiveBleProbe.R22Disable) {
        val report = probeCleanup.abandonedProbe.report
        report.noteAbandoned("the strap disconnected mid-run")
        publishR22DisableReport(report)
    }
    // #891: an ECG-gate write interrupted mid-verification is RENDERED, not dropped — it has already
    // written to the strap, so the user is told the read-back never landed. Clearing the tracker
    // re-closes the 121 read-back allowlist and makes any pending timer no-op.
    if (probes.ecgGateReport != null) {
        probes.ecgGateReport?.noteReadBackTimeout((sharing.ecgGateReadBackTimeoutMs / 1000).toInt())
        finishEcgGateWrite()
    }
    // #1061: a Broadcast-HR write interrupted mid-verification is likewise RENDERED, not dropped — it
    // has already written, so the user is told the read-back never landed (verdict silent).
    if (sharing.broadcastHrGateReport != null) {
        sharing.broadcastHrGateReport?.noteReadBackTimeout((sharing.ecgGateReadBackTimeoutMs / 1000).toInt())
        finishBroadcastHrWrite()
    }
    // #520/#891: the DIS strings belong to the link that just dropped; a stale variant must not keep an
    // MG-only capability unlocked for whatever connects next.
    probes._whoop5Variant.value = Whoop5Variant.UNKNOWN
    // #1635 / #1804: the probe-link-lost verdict must be emitted BEFORE reset() clears the probe
    // flags, and it needs the disconnect `status` (which reset() does not receive). A probe still
    // mid-subscribe when the link goes is stage 1 ending with the LINK; a probe mid-GET_CLOCK-wait
    // is stage 2. Both get a verdict line so the silence budget advances correctly — EXCEPT when the
    // link was terminated LOCALLY (status=22), which does not say which side ended it: our paths
    // produce a status 22, and so does the strap ending the link when a write is challenged. That is
    // unattributable rather than ours, so it does NOT charge the budget (#1804).
    //
    // Cancel the probe runnables BEFORE emitting the verdict, so a runnable already dequeued and
    // waiting to run cannot fire on the stale state. reset() cancels them again idempotently.
    handler.removeCallbacks(link.unbondedProbeStartRunnable)
    handler.removeCallbacks(link.unbondedProbeVerdictRunnable)
    if (link.unbondedProbeSubscribing || link.unbondedProbeAwaitingReply) {
        val uptime = if (link.connectedAtMs > 0L) diagnostics.diagnosticElapsedClock() - link.connectedAtMs else -1L
        if (unbondedProbeLinkLostIsLocalTeardown(status)) {
            val stage = if (link.unbondedProbeSubscribing) 1 else 2
            log(unbondedProbeLinkLostLocalTeardownLine(
                uptimeMs = uptime,
                stage = stage,
                localTeardownOrigin = link.lastLocalTeardown,
            ))
            // #1804: a local teardown cannot be attributed to either side from the status alone, so
            // it does NOT charge the silence budget. It DOES charge the inconclusive budget, so a
            // strap whose every link ends this way does not retry forever.
            chargeUnbondedProbeInconclusive()
        } else {
            log(
                if (link.unbondedProbeSubscribing) unbondedProbeLinkLostLine(
                    uptimeMs = uptime,
                    confirmedSubscribes = link.unbondedProbeSubscribed,
                    total = WHOOP5_NOTIFY_CHARS.size,
                ) else unbondedProbeLinkLostAskingLine(
                    uptimeMs = uptime,
                    waitedMs = if (link.unbondedProbeAskedAtMs > 0L)
                        diagnostics.diagnosticElapsedClock() - link.unbondedProbeAskedAtMs else -1L,
                ),
            )
            chargeUnbondedProbeSilence()
        }
    }
    if (!linkController.snapshot.isDown) linkEvent(LinkInput.Disconnected(if (link.intentionalDisconnect) "intentional" else "status=$status"))
    reset()

    val captureDevice = if (captureTarget != null && history.capturePriority.disconnected(link.gatt)) link.gatt?.device else null
    // close() can itself throw DeadObjectException on a dead binder — teardown must NEVER throw,
    // or the catch in safeGatt re-raises and we're back to the #314 crash. Swallow it.
    try { link.gatt?.takeUnless { it in link.releasedHandles }?.close() } catch (t: Throwable) { log("gatt.close() threw ${t.javaClass.simpleName} during teardown (ignored)") }
    link.gatt = null
    link.closingGatt = null
    link.gattOps = null
    capture.cmdCharacteristic = null

    if (captureTarget != null && captureDevice != null) {
        if (!link.autoReconnectPausedForBondLoop && history.capturePriority.reserved.value) {
            if (safeGatt("open replacement link", replacingClosedLink = true) { openGatt(captureDevice, false, true, captureTarget) }) {
                link.intentionalDisconnect = false
                flushStrapLogArchiveNow()
                return
            }
            // A refused open returns to normal backoff only while this selection still owns the request.
            if (history.capturePriority.reserved.value) link.intentionalDisconnect = false
        }
        history.capturePriority.clear()
    }
    if (link.autoReconnectPausedForBondLoop) {
        // #747: the bond keeps being refused, so auto-reconnect is paused: we stop hammering a strap that
        // can't bond (the epitaph + paused hint were already surfaced when the give-up tripped). The user
        // re-arms it by tapping Connect (clearPairingHintForUserConnect). We do NOT schedule a reconnect.
        log("Disconnected ${disconnectStatusLabel(status)}; auto-reconnect paused (strap keeps refusing to pair; tap Connect once it's free)")
        // #1539: a connect attempt CONSUMES the parked request, so re-park it — floored, so a reachable
        // strap that keeps refusing gets one attempt per window instead of a connect/refuse spin.
        standingConnectWhilePausedIfDue()
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            log("connect down (uptime ends)", com.noop.testcentre.TestDomain.CONNECTION)
            log("reconnect paused=bondLoop (strap refusing bond)", com.noop.testcentre.TestDomain.CONNECTION)
        }
    } else if (!link.intentionalDisconnect) {
        // Connection test mode: count + describe the reconnect churn, and mark the link down for the
        // uptime readout. Gated zero-cost (the CONNECTION bool is read before any string is built).
        // Diagnostic only - the reconnect logic below is unchanged. Twin of macOS, event-for-event:
        //  - a real drop AFTER a session (wasConnected) is the involuntary reconnect: increment the count
        //    THEN emit `connect down` + the plain `reconnect n=N` line (macOS didDisconnectPeripheral).
        //  - a FAILED connect (never reached STATE_CONNECTED) emits the `failedConnect` variant at the
        //    CURRENT count WITHOUT incrementing it (macOS didFailToConnect reports n but does not bump),
        //    so the reconnect-churn count means the same thing on both platforms.
        if (wasConnected) history.connReconnectCount += 1
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            // #1020: `via=` names WHICH of our own paths dropped it — bondWatchdog, keepAliveStall,
            // userDisconnect, releaseStrap or gattThrow:<op>. Five paths produced one string before,
            // which made a thousands-of-reconnects report undiagnosable from the log alone.
            val reason = connectionDownReason(status, link.lastLocalTeardown)
            if (wasConnected) {
                val heldMs = if (link.connectedAtMs > 0L) diagnostics.diagnosticElapsedClock() - link.connectedAtMs else -1L
                log("connect down (uptime ends${com.noop.analytics.ConnectionTrace.sessionHeldSuffix(heldMs)})",
                    com.noop.testcentre.TestDomain.CONNECTION)
                log("reconnect n=${history.connReconnectCount} reason=$reason", com.noop.testcentre.TestDomain.CONNECTION)
            } else {
                log("reconnect n=${history.connReconnectCount} failedConnect reason=$reason", com.noop.testcentre.TestDomain.CONNECTION)
            }
        }
        if (staleDirectBond) {
            link.staleDirectFailures++
            // Before `lastDevice = null` below: that handle is the only device left to act on here.
            val staleDevice = link.lastDevice
            if (staleDevice != null && shouldRemoveStaleBond(
                    optedIn = puffinExperiment.clearStaleBond,
                    // Belt and braces. `staleDirectBond` can only be set by the Easy-connect path,
                    // whose helpers match a 5/MG and which pins selectedModel to it — so this is
                    // already implied. Kept because `connectedFamily` fails CLOSED when it is stale
                    // (it holds the previous link's value), and the direction that matters is never
                    // removing a pairing we should not.
                    isWhoop5 = link.connectedFamily == DeviceFamily.WHOOP5,
                    osBonded = runCatching {
                        staleDevice.bondState == BluetoothDevice.BOND_BONDED
                    }.getOrDefault(false),
                    consecutiveStaleFailures = link.staleDirectFailures,
                    alreadyRemovedThisRun = link.staleBondRemoved,
                )
            ) {
                link.staleBondRemoved = true
                log(staleBondRemovalLine(link.staleDirectFailures, removeOsBond(staleDevice)))
            }
            log("Disconnected ${disconnectStatusLabel(status)} before the bonded fast-path reached a session — stale OS bond (attempt ${link.staleDirectFailures}); falling back to a scan")
            link.lastDevice = null
            // Two consecutive wiped-bond failures = the strap really reset its pairing (firmware
            // update / official WHOOP app re-bond), not a one-off transient drop. Surface the same
            // forget+re-pair guide the Mac shows (v1.73). We KEEP scanning so a fresh re-pair is
            // picked up automatically and the guide clears on the next successful connect.
            if (link.staleDirectFailures >= 2) {
                projection._state.update { it.copy(
                    reconnectGuide = """
                    Your strap's Bluetooth pairing was reset - usually by a WHOOP firmware update, or the official WHOOP app reconnecting. NOOP works fine on the new firmware; you just need to re-pair:

                    1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                    2. Open Settings → Bluetooth, find your WHOOP, and Forget / Unpair it.
                    3. Tap the band repeatedly until its LEDs flash blue (pairing mode).
                    4. Come back here and tap Connect.
                    """.trimIndent()
                ) }
            }
            // #1030 (ryanbr): route through scheduleReconnect so this backoff timer is cancellable
            // and can't tear down a link that returns before it fires.
            scheduleReconnect(decideReconnect(status, LinkReconnectBond.STALE).delayMs) { connectFromSystem(link.selectedModel) }
            flushStrapLogArchiveNow()
            return
        }
        val dev = link.lastDevice
        if (dev != null && isPreferred(dev)) {
            // Reconnect DIRECTLY to the strap we already know (autoConnect=true): the OS reconnects
            // as soon as it's reachable, with no scan and no advertisement required — fixing the
            // dropout loop where a bonded strap that wasn't advertising could never be re-found by
            // scanning, leaving the user stuck until they forced pairing mode (#61).
            // Multi-WHOOP: gated on [isPreferred] so an involuntary reconnect can never re-attach to a
            // strap that is no longer the active-pinned one — if [lastDevice] isn't the pinned strap we
            // fall through to the pin-aware rescan below (mirrors macOS re-asserting the pin on every
            // reconnect). On the single-WHOOP path [preferredAddress] is null → isPreferred is always
            // true → byte-for-byte unchanged.
            // Capped-exponential backoff (3,6,12,24,48,60s) so a strap that's genuinely out of
            // range stops hammering BLE — replaces the old fixed delay. The counter
            // resets on the next STATE_CONNECTED and on an explicit user Connect. (#48)
            val aclHeld = isStrapAclHeld(dev.address)
            link.lastDisconnectWasAclHeld = aclHeld
            val decision = decideReconnect(status, LinkReconnectBond.KNOWN, aclHeld)
            val directDelay = decision.delayMs
            val passiveReconnect = decision.passive
            log("Disconnected ${disconnectStatusLabel(status)}; reconnecting ${if (passiveReconnect) "passively" else "directly"} in ${directDelay / 1000}s (attempt ${link.failedReconnectAttempts}$heldSuffix${if (aclHeld) ", ACL-held" else ""})")
            // #1030 (ryanbr): cancellable backoff timer (see scheduleReconnect).
            scheduleReconnect(directDelay) { connectToDevice(dev, autoConnect = passiveReconnect) }
            // #2406: only the PASSIVE handoff is the silence worth timing. `autoConnect = true` is
            // not the same thing: the radio-on re-arm, the two bond-loop probes and the launch
            // auto-reconnect all pass it, and none of them is a wait the app chose to sit out.
            //
            // Stamped AFTER scheduleReconnect, which opens with cancelPendingReconnect() and so
            // clears this field. Stamping first set it and wiped it microseconds later, leaving the
            // line unreachable: a 23 Sep field log has two passive reconnects and none of it.
            if (passiveReconnect) link.passiveReconnectSinceMs = diagnostics.diagnosticElapsedClock()
        } else {
            link.lastDisconnectWasAclHeld = false
            val rescanDelay = decideReconnect(status, LinkReconnectBond.UNKNOWN).delayMs
            log("Disconnected ${disconnectStatusLabel(status)}; rescanning in ${rescanDelay / 1000}s (attempt ${link.failedReconnectAttempts}$heldSuffix)")
            // #1030 (ryanbr): cancellable backoff timer (see scheduleReconnect).
            scheduleReconnect(rescanDelay) { connectFromSystem(link.selectedModel) }
        }
    } else {
        log("Disconnected (intentional)")
        // A user-initiated teardown ends the churn count for the run and marks the link down so the
        // uptime readout reads "not connected" rather than a stale uptime. Gated zero-cost. Twin of macOS.
        history.connReconnectCount = 0
        if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            log("connect down (intentional)", com.noop.testcentre.TestDomain.CONNECTION)
        }
    }
    flushStrapLogArchiveNow()
}

/** Clear per-connection state. Port of the flag resets in didConnect / didDisconnectPeripheral. */
internal fun WhoopClientAssembly.reset() {
    capture.mgRecon.onDisconnected(deviceId, history.connectGeneration)
    handler.removeCallbacks(link.closeRevokedLink)
    cancelLinkRunnables()
    link.discoveryRetried = false
    operations.reset()
    commands.expectedWrite = null
    disarmWriteGate()
    link.explicitBondRequestedThisLink = false   // #1635: one createBond attempt per link
    link.sawBondTransitionThisLink = false
    // explicitBondRequestedAtMs is deliberately NOT cleared here. An OS pairing routinely completes
    // AFTER the GATT link that asked for it has dropped, so clearing on teardown would leave the
    // BOND_BONDED transition — the one that matters most — arriving with no timing at all, which is
    // exactly the gap this stopwatch was added to close. It is overwritten by the next request, and a
    // stale value can only ever produce a large elapsed against a label that names what it measures.
    // #1635: the probe is per LINK — its whole basis is one stable link's behaviour, and carrying the
    // "already asked" flag across a reconnect would let one silent link retire the experiment. The
    // REFUSAL, by contrast, is persisted per device: that one is the strap's answer, not the link's.
    // Cancel BEFORE clearing the flags: a runnable already dequeued and waiting to run would otherwise
    // see the cleared state, which is harmless, but one still queued must not reach the next link.
    handler.removeCallbacks(link.unbondedProbeStartRunnable)
    handler.removeCallbacks(link.unbondedProbeVerdictRunnable)
    // The probe-link-lost verdict (stage 1 or 2) is emitted from handleDisconnect BEFORE reset(),
    // because it needs the disconnect `status` to classify a local teardown (#1804) and reset() is
    // status-agnostic. The flag clears below stay here so the next link starts clean regardless of
    // which path reached reset().
    link.unbondedProbeStartedThisLink = false
    link.unbondedProbeSkipLogged = false
    link.unbondedProbeDeferrals = 0
    link.disChainInFlight = false
    link.unbondedProbeSubscribed = 0
    link.unbondedProbeSubscribing = false
    link.unbondedProbeAwaitingReply = false
    link.unbondedProbeEvidence = UnbondedProbeEvidence.NONE
    link.helloWrittenThisLink = false
    link.backfillDeferralsThisLink = 0
    // The deferral run is deliberately NOT cleared: it counts ACROSS connections AND across process
    // restarts (it lives in SharedPreferences), which is the only way a permanent deferral is
    // distinguishable from a pending one.
    link.familyEstablished = false   // the next link re-establishes it at service discovery
    link.loggedFirmwareGate = null
    cancelR22EnableBurst()
    clearMgConfigReadBackCache()
    link.clientHelloWriteAtMs = null
    link.seq.set(0)
    bumpOffloadGeneration()
    commands.pendingRetry?.let { onPendingWriteDropped(it, "link-reset") }
    while (true) {
        val queued = commands.writeQueue.poll() ?: break
        queued.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(queued, "link-reset")
    }
    commands.cccdQueue.clear()
    commands.writeInFlight = false
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    commands.pendingRetry = null
    commands.writeRetries = 0
    commands.bondWriteOutstanding = false   // #791: a stale flag would suppress a legitimate cancel next session
    handler.removeCallbacks(commands.drainCccdRetryRunnable)
    livePersistence.resubscribedSinceData = false
    livePersistence.hrCccdRecovered = false
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    commands.cccdInFlight = false
    operations.wake()
    commands.cccdInFlightChar = null
    commands.cccdRetriesByChar.clear()
    commands.confirmedNotifyChars.clear()
    projection._state.update { it.copy(subscriptionsReady = false, writeStalled = false) }
    commands.sessionStarted = false
    commands.rawDumpedRespCmds.clear()   // #900: re-arm the per-command raw-frame dump for the next connection
    link.serviceDiscoveryRunnable?.let { handler.removeCallbacks(it) }
    link.serviceDiscoveryRunnable = null
    // Clear the onMtuChanged dedup (#50) so the first MTU callback of the NEXT connection — even to
    // the same strap with the same granted mtu — is never mistaken for a duplicate of the last one.
    link.lastMtuValue = -1
    link.lastMtuAtMs = 0L
    link.mtuRequestedAtMs = 0L   // #1066: don't measure settle time across a connection boundary
    link.lastBatteryEventAtMs = null
    // L1: snapshot negotiated PHY before clearing per-link PHY state so LINK_LOST ledger finalization
    // records the actual negotiated PHY rather than the config toggle.
    val lostPhyLabel = offloadPhyLabel(link.negotiatedTxPhy, link.negotiatedRxPhy, deviceCommands.fastLinkPhyEnabled)
    link.negotiatedTxPhy = null
    link.negotiatedRxPhy = null
    link.phy2mRequestedThisLink = false
    link.phy2mDeclinedThisLink = false
    // The strap forgets the realtime-HR toggle across a disconnect; the post-bond branch re-arms it
    // from [wantsRealtime]. Clear only the "what we last sent" flag — the screen/preference WANTS
    // ([screenWantsRealtime]/[keepStreamForData]/[wantsRealtime]) are intent and must survive a
    // reconnect so the stream comes back automatically.
    livePersistence.realtimeArmed = false
    commands.realtimeAcceptedOnWireThisLink = false

    // Reset offload state so the next connect starts a fresh session (port of the backfill
    // flag resets in didDisconnectPeripheral). Timers are handler-posted, so cancel them here.
    history.activeRecovery = null
    history.activePartialRetry = null
    history.backfillStarted = false
    // #520: a re-connect must re-read the DIS identity (the strap may be a different one).
    history.disRead = false
    history.disLanded.clear()
    diagnostics.disSerial = null
    diagnostics.disHwRev = null
    diagnostics.disModelNumber = null
    synchronized(livePersistence.collectorLock) { livePersistence.lastBanked2a19Pct = null }
    livePersistence.clearStandardHrContactCache()
    // #1007: a burst cut short by a disconnect never reaches exitBackfilling — that path is only
    // HISTORY_COMPLETE / timeout / user-abort — so without this the throughput line simply would not
    // appear, and its ABSENCE is ambiguous: no offload at all, or one that was interrupted? For a
    // battery question those are opposite answers (the interrupted one spent radio for nothing).
    // Logged here rather than by calling exitBackfilling, which would also release the connection
    // priority and PHY and record a sync outcome — behaviour, on a path that does none of it today.
    if (history.backfilling && history.backfillStartedAtMs > 0L) {
        log("Backfill: ${offloadThroughputLine(history.offloadFramesThisSession,
            diagnostics.diagnosticElapsedClock() - history.backfillStartedAtMs)} (interrupted)")
    }
    completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    val lostAttemptId = history.activeOffloadAttemptId
    if (history.backfilling && lostAttemptId > 0L) {
        rememberHistoryObservation()
        history.activeOffloadAttemptId = 0L
        val lostRangeBefore = diagnostics.activeOffloadRangeBefore
        diagnostics.activeOffloadRangeBefore = null
        finalizeOffloadAttempt(
            attemptId = lostAttemptId,
            deviceKey = diagnostics.activeOffloadDeviceKey,
            firmware = diagnostics.activeOffloadFirmware ?: projection._state.value.strapFirmware,
            mode = diagnostics.activeOffloadMode,
            end = com.noop.ble.offload.OffloadEnd.LINK_LOST,
            startedAtMs = diagnostics.activeOffloadStartedAtMs,
            endedAtMs = diagnostics.diagnosticWallClock(),
            rangeBefore = lostRangeBefore,
            rangeAfter = null,
            recordsDecoded = history.backfiller.sessionDecodedRecords,
            frames = maxOf(history.offloadFramesThisSession, history.backfiller.sessionFrames),
            bytes = history.backfiller.sessionBytes,
            chunks = history.backfiller.sessionChunks,
            endRepeats = history.backfiller.sessionEndRepeats,
            msSinceLastEnd = history.backfiller.msSinceLastEnd(),
            acksSent = history.ackedChunksThisSession,
            liveHrSeen = diagnostics.liveHrSeenThisLink,
            connPriority = if (link.connectionPriorityEnabled) "HIGH" else "BALANCED",
            phy = lostPhyLabel,
        )
    }
    diagnostics.liveHrSeenThisLink = false
    history.backfilling = false
    history.consoleFrameSeenThisChunk = false
    history.nonConsoleFrameSeenThisChunk = false
    history.unconfirmedHistoryAttemptTokens.clear()
    history.linkHasUnsettledHistoryAttempt = false
    projection.transferLease.endHistory()
    projection.registryLinkOwner = null
    capture.deferredImuConnect = null
    capture.imuSession.linkChanged(up = false)
    livePersistence.backfillDrain.reset()
    history.backfiller.linkEnded()   // an END still writing from this link must not ack on the next one
    livePersistence.wristEventThisLink = null   // only a wrist event seen on the next link may excuse its empty offload
    if (projection._state.value.wristThisLink != null) projection._state.update { it.copy(wristThisLink = null) }
    diagnostics.strapNewestTs = null
    diagnostics.strapNewestTsWall = null
    diagnostics.lastStructuredRange = null
    history.backfiller.sessionRangeAtStart = null
    history.offloadFramesThisSession = 0
    history.lastOffloadFrameAtMs = 0L   // #174: don't carry a stale cooldown reference into the next session
    history.historicalKickSent = false
    history.whoop5HistoryAttempts = 0
    // #580: a fresh connection earns a fresh empty-offload streak — a strap that was history-empty last
    // session might bank this time (or vice-versa). (The published flag is cleared in disconnectedLiveState.)
    historyController.resetWhoop5EmptyOffload()
    // #364: the auto-continue streak + spin-detector are per-connection — a fresh connection earns a
    // fresh budget of back-to-back re-kicks and restarts its trim-advance comparison from scratch.
    diagnostics.consecutiveAutoContinues = 0
    diagnostics.lastSessionEndTrim = null
    // A mid-offload link drop must still flush the capture file (summary already logged or not —
    // don't double-log it here).
    closeWhoop5BackfillCapture(flushSummary = false)
    cancelPeekEndQuiet()
    handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
    stopBackfillTimer()
    stopKeepAlive()
    // The bonded-handshake watchdog (#50) is per-connection — cancel it so a pending bounce can't
    // fire after the link is already down (it would otherwise re-enter a dead/null gatt).
    cancelBondWatchdog()

    // Fresh reassembler per connection. The macOS BLEManager reassigns a NEW Reassembler on each
    // connect (BLEManager.swift:183); matching that here stops a partial/garbage frame left over
    // from one session wedging the live stream after a reconnect (so the keep-alive's link-bounce
    // actually recovers a frozen stream).
    link.reassembler.reset()
}

/**
 * Permanently release this client's background scope, observers, timers, and pending admissions.
 * Never quits [handler]'s looper — only the owner of a dedicated [android.os.HandlerThread]
 * (e.g. [com.noop.NoopApplication.disposeBleExecutionOwner]) quits its thread. Idempotent.
 */
internal fun WhoopClientAssembly.shutdown() {
    disposed = true
    invalidateSerialLink()
    if (dispatchGattCallback { performActorShutdown() }) return
    performActorShutdown()
}

/**
 * Runs full actor teardown and awaits its completion before returning. Used by
 * [com.noop.NoopApplication.disposeBleExecutionOwner] off Main and off the actor thread so
 * pending admissions/receipts settle cleanly before `quitSafely()`.
 */
internal fun WhoopClientAssembly.shutdownAndAwaitActorTeardown(timeoutMs: Long = 2_000L): Boolean {
    disposed = true
    invalidateSerialLink()
    if (Looper.myLooper() == handler.looper) {
        performActorShutdown()
        return true
    }
    val done = java.util.concurrent.CountDownLatch(1)
    val posted = handler.post {
        try {
            performActorShutdown()
        } finally {
            done.countDown()
        }
    }
    if (!posted) return false
    return runCatching { done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
}

@SuppressLint("MissingPermission")
private fun WhoopClientAssembly.performActorShutdown() {
    disposed = true
    runCatching {
        context.getSharedPreferences(PuffinExperiment.PREFS, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(commands.experimentPrefListener)
        com.noop.prefs.NoopPrefs.of(context)
            .unregisterOnSharedPreferenceChangeListener(commands.noopPrefListener)
    }
    scanOwner.cancel()
    runCatching { stopScan() }
    handler.removeCallbacks(link.scanTimeoutRunnable)
    handler.removeCallbacks(link.scanFallbackRunnable)
    handler.removeCallbacks(target.strapListenRunnable)
    cancelPendingReconnect()
    cancelLinkRunnables()
    invalidatePendingRetryTimer()
    cancelR22EnableBurst()
    disarmWriteGate()
    cancelBondWatchdog()
    stopBackfillTimer()
    stopKeepAlive()
    cancelPeekEndQuiet()
    handler.removeCallbacks(livePersistence.backfillTimeoutRunnable)
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    handler.removeCallbacks(commands.drainCccdRetryRunnable)
    handler.removeCallbacks(capture.captureReplacementTimeout)
    handler.removeCallbacks(capture.ecgStopQuietWindowRunnable)
    handler.removeCallbacks(link.closeRevokedLink)
    handler.removeCallbacks(strapLog.logRevisionBumpRunnable)
    operations.reset()
    if (history.backfilling) {
        sendBestEffortAbortHistorical("shutdown")
        history.backfiller.linkEnded()
        exitBackfilling("shutdown")
    } else {
        bumpOffloadGeneration()
        completePendingPostAttemptRange(rangeAfter = null, allowAutoContinue = false)
    }
    commands.pendingRetry?.let {
        it.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(it, "shutdown")
    }
    commands.pendingRetry = null
    while (true) {
        val queued = commands.writeQueue.poll() ?: break
        queued.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(queued, "shutdown")
    }
    commands.cccdQueue.clear()
    commands.writeInFlight = false
    commands.cccdInFlight = false
    commands.cccdInFlightChar = null
    link.gatt?.let { active ->
        runCatching { active.disconnect() }
        runCatching { active.close() }
    }
    link.gatt = null
    link.gattOps = null
    capture.cmdCharacteristic = null
    deviceCommands.revokedGatt?.let { revoked ->
        runCatching { revoked.close() }
    }
    deviceCommands.revokedGatt = null
    val released = link.releasedHandles.toList()
    link.releasedHandles.clear()
    for (handle in released) {
        runCatching { handle.close() }
    }
    ioScope.cancel()
    if (history.defaultHistoryOffloadLedgerLazy.isInitialized()) {
        runCatching { history.defaultHistoryOffloadLedgerLazy.value.close() }
    }
    runCatching {
        diagnostics.diagnosticWriter.shutdown()
        diagnostics.diagnosticWriter.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)
    }
    flushStrapLogArchiveNow()
}

/** Coerce a parsed value to an Int list (rr_intervals may arrive as List<Int> or IntArray). */
@Suppress("UNCHECKED_CAST")
internal fun WhoopClientAssembly.intArrayValue(v: Any?): List<Int>? = when (v) {
    is List<*> -> v.mapNotNull { (it as? Number)?.toInt() }
    is IntArray -> v.toList()
    else -> null
}

/** Coerce a parsed value to a Double (battery_pct may arrive as Double or Int). */
internal fun WhoopClientAssembly.doubleValue(v: Any?): Double? = (v as? Number)?.toDouble()


internal fun WhoopClientAssembly.newScanCallback(): ScanCallback = object : ScanCallback() {
    @SuppressLint("MissingPermission")
    override fun onScanResult(callbackType: Int, result: ScanResult) {
        if (this !== link.activeScan || !link.scanning) return
        val device: BluetoothDevice = result.device
        val name = result.scanRecord?.deviceName ?: device.name ?: "unknown"
        // The raw name goes to the DEVICE LIST (the user's own screen, where they need to recognise
        // their strap); only the log gets the model-only form. See logSafeDeviceName.
        val safeName = logSafeDeviceName(name)
        // #1635: what the strap ADVERTISED, once per scan session. The open question on that issue
        // is whether a refusing strap was in pairing mode, and a strap that accepts pairing should
        // advertise differently — but nothing recorded the advertisement, so no log could say.
        // Structure only, never payload: see ScanAdvertisementSummary. Test Centre gated.
        if (!link.advertisementLogged && decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
            link.advertisementLogged = true
            val rec = result.scanRecord
            log(
                ScanAdvertisementSummary.line(
                    flags = rec?.advertiseFlags?.takeIf { it >= 0 },
                    serviceUuids = rec?.serviceUuids?.map { it.uuid.toString() } ?: emptyList(),
                    serviceDataLengths = rec?.serviceData?.entries
                        ?.associate { it.key.uuid.toString() to (it.value?.size ?: 0) } ?: emptyMap(),
                    manufacturerDataLengths = (0 until (rec?.manufacturerSpecificData?.size() ?: 0))
                        .associate { i ->
                            val k = rec!!.manufacturerSpecificData.keyAt(i)
                            k to (rec.manufacturerSpecificData.valueAt(i)?.size ?: 0)
                        },
                    txPower = rec?.txPowerLevel?.takeIf { it != Int.MIN_VALUE },
                    localNameLength = ScanAdvertisementSummary.localNameLength(rec?.deviceName),
                    connectable = result.isConnectable,
                ),
            )
        }
        // #716: the seeded "my-whoop" device has model "WHOOP" (no generation). Once a live
        // scan confirms which service family the strap advertises, stamp the correct model so
        // forRegistryModel returns the right DeviceFamily (fixes skin-temp ADC scale + display).
        if (!link.modelStamped) {
            link.modelStamped = true
            ioScope.launch {
                val stale = repository.pairedDevices().firstOrNull {
                    it.status == "active" && it.model == "WHOOP"
                }
                if (stale != null) {
                    val correct = if (link.selectedModel == WhoopModel.WHOOP4) "WHOOP 4.0" else "WHOOP 5.0 / MG"
                    repository.setDeviceModel(stale.id, correct)
                    log("Updated device model from \"WHOOP\" to \"$correct\" (#716)")
                }
            }
        }
        val advertisedServiceUuids = result.scanRecord?.serviceUuids
            ?.map { it.uuid.toString().lowercase() }
            .orEmpty()
        val scanDecision = whoopGattScanDecision(link.selectedModel.service.toString(), advertisedServiceUuids)
        if (!scanDecision.shouldConnect) {
            scanDecision.unsupportedFamily?.let { family ->
                log("Discovered $safeName (rssi ${result.rssi}) — ${family.diagnosticUnsupportedMessage}")
                projection._state.update { it.copy(statusNote = family.diagnosticUnsupportedMessage) }
                return
            }
            log("Discovered $safeName (rssi ${result.rssi}) without ${link.selectedModel.displayName} service — ignoring")
            return
        }
        // Multi-WHOOP present-scan (Add-a-device wizard, MW-4): accumulate the strap, do NOT
        // auto-connect, and return before touching the connect flow. Only reachable when the wizard
        // turned on [scanningForList] via scanForWhoops(); on the default path this branch is skipped
        // entirely and the auto-connect code below runs exactly as before.
        if (probes.scanningForList) {
            val addr = device.address ?: return
            val list = target._discoveredWhoops.value.toMutableList()
            val item = WhoopBleClient.DiscoveredWhoop(address = addr, name = name.takeIf { it != "unknown" }, rssi = result.rssi)
            val i = list.indexOfFirst { it.address == addr }
            if (i >= 0) list[i] = item else list.add(item)   // refresh RSSI / append
            target._discoveredWhoops.value = list
            return
        }
        // Multi-WHOOP preferred-peripheral filter (MW-2): when the app has pinned a specific strap,
        // ignore any OTHER discovered WHOOP and keep scanning. When [preferredAddress] is null (the
        // single-WHOOP default) this guard is skipped and the original "connect to the first
        // discovered" path below is byte-for-byte unchanged.
        val preferred = target.preferredAddress
        if (preferred != null && !device.address.equals(preferred, ignoreCase = true)) {
            log("Discovered $safeName (${device.address}) — not the preferred strap; ignoring")
            return
        }
        // An entry that names no strap must not decide on one advertisement: listen for a moment and
        // let the core choose between the one strap present and a question (StrapClaim). The
        // not-found timeout and the family rotation are cancelled here rather than at the connect,
        // because a strap of the selected family HAS answered — only which one is still open.
        val addr = device.address
        if (preferred == null && addr != null && target.entryNamesStrap != true) {
            // A strap of the selected family HAS answered, so the not-found timeout and the family
            // rotation have done their job; only WHICH strap is still open. Everything after this
            // runs on the main looper, where the heard-straps map and the window live: this callback
            // arrives on a binder thread, and a plain map written from both is a race.
            handler.removeCallbacks(link.scanTimeoutRunnable)
            handler.removeCallbacks(link.scanFallbackRunnable)
            val heard = CoreBle.Heard(addr, name.takeIf { it != "unknown" }, result.rssi)
            handler.post { if (this === link.activeScan) noteHeardStrap(device, heard, safeName) }
            return
        }
        log("Discovered $safeName (rssi ${result.rssi}) — connecting")
        // Found it: cancel the not-found timeout AND the family-rotation fallback, then reflect
        // progress in the UI. (PR#195)
        handler.removeCallbacks(link.scanTimeoutRunnable)
        handler.removeCallbacks(link.scanFallbackRunnable)
        // Persist the family that actually advertised so the next scan starts on the right service —
        // this is what makes a one-time rotation stick after a stale-preference reconnect. (PR#195)
        persistSelectedModel(link.selectedModel)
        projection._state.update { it.copy(statusNote = "Found $name, connecting…") }
        // Port of didDiscover: stop scanning, then connect to this peripheral.
        stopScan()
        connectToDevice(device, alreadyAuthorised = true)   // #1881: a scan result is already authorised
    }

    override fun onScanFailed(errorCode: Int) {
        if (this !== link.activeScan) return
        link.scanning = false
        // A duplicate-start failure leaves the original Android registration alive. Unregister it even
        // though the scan state is already false, so dismissal and the next Rescan start cleanly.
        stopScan()
        handler.removeCallbacks(link.scanTimeoutRunnable)
        val failureLine = "Scan failed: ${scanFailureLabel(errorCode)}"
        projection._state.update { it.copy(scanning = false, statusNote = failureLine) }
        log(failureLine)
    }
}
