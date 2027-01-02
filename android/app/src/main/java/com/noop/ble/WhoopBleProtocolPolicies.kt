package com.noop.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.le.ScanSettings
import com.noop.protocol.BatteryPackInfo
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import java.util.UUID
import com.noop.ble.gatt.GattQueue
import com.noop.ble.link.LinkController

// Keep the existing nested binary names until the Kotlin toolchain supports nested aliases.
typealias DiscoveredWhoop = WhoopBleClient.DiscoveredWhoop
typealias StrapQuestion = WhoopBleClient.StrapQuestion
typealias ClockQuestion = WhoopBleClient.ClockQuestion
typealias LinkIdentitySnapshot = WhoopBleClient.LinkIdentitySnapshot
typealias SerialOrigin = WhoopBleClient.SerialOrigin

open class WhoopProtocolDefaults internal constructor() {
    val DEFAULT_DEVICE_ID = com.noop.ble.DEFAULT_DEVICE_ID
    val WHOOP4_SERVICE get() = com.noop.ble.WHOOP4_SERVICE
    val WHOOP5_SERVICE get() = com.noop.ble.WHOOP5_SERVICE
    val WHOOP5_CMD_WRITE_CHAR get() = com.noop.ble.WHOOP5_CMD_WRITE_CHAR
    val WHOOP5_CAPTURE_FILE = com.noop.ble.WHOOP5_CAPTURE_FILE
    val CAPTURE_LOG_FILE = com.noop.ble.CAPTURE_LOG_FILE
    val WAITING_DEVICE_CONFIG_PROBE = com.noop.ble.WAITING_DEVICE_CONFIG_PROBE
    fun rssiReadingIsUsable(rssi: Int): Boolean = com.noop.ble.rssiReadingIsUsable(rssi)
    fun isOffloadFrame(frame: ByteArray, family: DeviceFamily): Boolean = com.noop.ble.isOffloadFrame(frame, family)
    internal fun maverickHapticBody(payload: ByteArray): ByteArray = com.noop.ble.maverickHapticBody(payload)
}

internal const val TAG = "WhoopBleClient"

/** #2384: the `HR notify:` line, so a strap log says whether the standard 0x2A37 profile is
 *  delivering anything at all, and whether what it delivered was usable.
 *
 *  iOS has printed this line since #14, the day after its standard-profile parser landed; Android
 *  never did, and the difference is not cosmetic. A reporter's 5/MG banked `live hr=0 rr=0` on ten consecutive links
 *  while the historical offload ran perfectly, and their Android log could not distinguish the two
 *  explanations: the strap never notified on 0x2A37, or it notified with a value
 *  [parseStandardHr] drops on its 30..220 plausibility check without a word. Those call for
 *  opposite fixes, and the epitaph's link-wide frame tally cannot tell them apart either.
 *
 *  ` ignored` marks the second case, and is the SAME range the value gate uses: if this line says
 *  ignored, the reading did not reach the UI or the store, and if the line is absent entirely the
 *  characteristic is silent. Twin of the Swift `BLEManager.standardHrNotifyLine`, so one strap log
 *  per platform describing one stream reads identically. */
internal fun standardHrNotifyLine(hr: Int, rrCount: Int): String {
    val plausibility = if (hr in 30..220) "" else " ignored"
    return "HR notify: $hr bpm$plausibility, rr=$rrCount"
}

/** Rate-limit for [standardHrNotifyLine]: the profile runs at about 1 Hz, so an unconditional
 *  line would bury the rest of the capture. One every 30s answers what it exists to answer, which
 *  is whether the stream is alive and what shape its readings are, not every beat.
 *
 *  Emits on a zero [lastEmitMs] (the first reading of a link is the one most worth having) and on
 *  a BACKWARDS clock, matching [shouldEmitLiveInsertFailure] next door: `currentTimeMillis` is
 *  wall time and can step back, and comparing only forwards would strand the stamp in the future
 *  and silence the line indefinitely. Apple's twin compares `Date`s inline and silences on that
 *  step instead; the WORDING is pinned across platforms, this cadence policy deliberately is not. */
internal fun shouldLogStandardHrNotify(
    lastEmitMs: Long,
    nowMs: Long,
    minGapMs: Long = 30_000L,
): Boolean = lastEmitMs <= 0L || nowMs < lastEmitMs || nowMs - lastEmitMs >= minGapMs

/** #2387: the outcome token on a `session ended` line, so a timeout says whether it achieved anything.
 *
 *  A WHOOP 4.0 routinely ends a PRODUCTIVE offload on the idle timeout, because that firmware
 *  finishes without emitting HISTORY_COMPLETE. The line said `reason=timeout` either way and the
 *  rows landed on the NEXT line, so the alarming half read first and the outcome second. A reporter
 *  read six of these as six interrupted syncs; so did the maintainer reviewing their log, after
 *  reading the code that says otherwise. Four of those timeouts had banked 56,879, 183,266, 37,645
 *  and 40,386 rows.
 *
 *  Rows, not frames: a stalled session still receives frames, and rows is what the summary line
 *  beside this one reports, so the two cannot disagree. Same test [shouldNotifySuccessfulOffload]
 *  already applies. Empty for any other reason, so HISTORY_COMPLETE and the disconnect paths are
 *  byte-identical to before. Twin of the Swift `BLEManager.sessionEndedOutcome`. */
internal fun sessionEndedOutcome(reason: String, bankedRows: Boolean): String =
    if (reason != "timeout") "" else if (bankedRows) " outcome=drained" else " outcome=nothing-banked"

internal fun shouldNotifySuccessfulOffload(
    reason: String,
    bankedRows: Boolean,
    attemptHeld: Boolean = false,
): Boolean = !attemptHeld && (reason == "HISTORY_COMPLETE" || (reason == "timeout" && bankedRows))

/**
 * Pure post-offload pending-sync predicate shared by [WhoopHistoryStore] and unit tests.
 * A held attempt (`heldBecause != null || firstHeldBecause != null || isStalled`) that banks 0 new
 * rows on retry is NOT a phantom gap — the strap is re-sending an unresolved held block while real
 * backlog sits behind it, so the gap stays visible when not future-dated.
 */
internal fun postOffloadPendingSync(
    newestUnix: Long?,
    frontierUnix: Long?,
    wallNowUnix: Long,
    persistedSensorRows: Boolean,
    attemptHeld: Boolean,
    thresholdSec: Long = AUTO_CONTINUE_BEHIND_GAP_SECONDS,
): Boolean = newestUnix != null && frontierUnix != null &&
    !isFutureDatedNewest(newestUnix, wallNowUnix) &&
    (persistedSensorRows || attemptHeld) &&
    (newestUnix - frontierUnix) > thresholdSec
/**
 * Cap on the in-app strap-log ring buffer (for the "Share strap log" diagnostics export).
 * Raised from the old ~1h (2,000 lines) to retain a rolling ~24h of activity (#510 —
 * maddognik's protocol RE wants a full day to correlate against): a busy live session emits a
 * few lines a minute, so 5,000 short lines comfortably spans a day while staying well under
 * ~1 MB — bounded, never unbounded. Matches the Swift `LiveState.maxLogLines`.
 */
internal const val LOG_BUFFER_MAX = 5000

/** Where the #1263 ring kept the log in SharedPreferences, read once to carry it over to disk
 *  ([com.noop.ble.StrapLogArchive]). The same keys as iOS's UserDefaults ring: the tail newline-joined,
 *  the runs a JSON array of newline-joined blocks, each beginning with its header. */
internal const val LEGACY_STRAP_LOG_TAIL_KEY = "strapLog.tail"
internal const val LEGACY_STRAP_LOG_GENERATIONS_KEY = "strapLog.generations"

/**
 * Fallback device id when the registry has no active device yet (fresh install before the v8
 * migration seeds it, or an all-archived registry). Matches the Swift default and the legacy
 * hardcoded id, so behaviour is unchanged today — the registry resolves to exactly this string.
 */
internal const val DEFAULT_DEVICE_ID = "my-whoop"

/**
 * Build the WHOOP 5/MG ("maverick") haptic body from a 4.0-shaped `[patternId, loops, 0, 0, 0]`
 * payload, carrying the repeat count through to the wire.
 *
 * Layout (docs/BLE_REVERSE_ENGINEERING.md:771):
 * ```
 *   [0]      REVISION_1 = 0x01
 *   [1..8]   effects x8 — the "notify" preset (47, 152, then 0)
 *   [9..10]  loopControl, u16 LE  — left 0, as in the shipped alarm body
 *   [11]     overallLoop          — the repeat count (was hardcoded 0)
 * ```
 *
 * #926: byte 11 used to be 0 unconditionally, which is why every BuzzPattern felt the same on a
 * 5/MG.
 *
 * HARDWARE-CONFIRMED on a WHOOP 5/MG: `overallLoop` counts the repeats that follow the FIRST
 * pulse, not the total — writing 3 produced FOUR buzzes. So it is written as `loops - 1`, and
 * the model explains the old behaviour exactly: the shipped 0 meant "no repeats" = the single
 * buzz every pattern used to give. It also matches `AlarmPayload`, which ships this same effects
 * pair with overallLoop=7 (pinned by AlarmPayloadTest) for an alarm's long buzz train.
 *
 * Note the consequence: `loops = 1` reproduces the previously shipped, hardware-verified
 * constant byte-for-byte, so this change is strictly additive — it only moves byte 11, and only
 * when the caller asked for more than one pulse.
 *
 * Clamped to 1..8 (overallLoop 0..7), 7 being the largest value evidenced by the alarm body.
 * Defensive: a payload shorter than 2 bytes (never emitted by [buzz], but [send] is generic)
 * falls back to a single pulse rather than indexing out of bounds.
 */
internal fun maverickHapticBody(payload: ByteArray): ByteArray {
    val loops = if (payload.size >= 2) (payload[1].toInt() and 0xFF).coerceIn(1, 8) else 1
    return byteArrayOf(
        0x01,                                   // [0]     REVISION_1
        47, 152.toByte(), 0, 0, 0, 0, 0, 0,     // [1..8]  effects x8 ("notify" preset)
        0, 0,                                   // [9..10] loopControl u16 LE
        (loops - 1).toByte(),                   // [11]    overallLoop = repeats AFTER the first
    )
}

// MARK: GATT UUIDs (authoritative, from BLEManager.swift / FINDINGS.md).
//
// WHOOP 4.0 custom service + its four characteristics. The shared contract also lists a
// WHOOP5 service UUID; we scan for both so a v5 strap is discoverable, but the verified
// characteristic/bond flow is the v4 layout (the only hardware-verified path).
internal val WHOOP4_SERVICE: UUID = UUID.fromString("61080001-8d6d-82b8-614a-1c8cb0f8dcc6")
internal val CMD_WRITE_CHAR: UUID = UUID.fromString("61080002-8d6d-82b8-614a-1c8cb0f8dcc6")   // CMD → strap
internal val CMD_NOTIFY_CHAR: UUID = UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6")  // responses
internal val EVENT_NOTIFY_CHAR: UUID = UUID.fromString("61080004-8d6d-82b8-614a-1c8cb0f8dcc6") // events
internal val DATA_NOTIFY_CHAR: UUID = UUID.fromString("61080005-8d6d-82b8-614a-1c8cb0f8dcc6")  // data (fragmented)

internal val WHOOP5_SERVICE: UUID = UUID.fromString("fd4b0001-cce1-4033-93ce-002d5875f58a")
// WHOOP 5.0/MG command-write char — takes the static CLIENT_HELLO (EXPERIMENTAL).
internal val WHOOP5_CMD_WRITE_CHAR: UUID = UUID.fromString("fd4b0002-cce1-4033-93ce-002d5875f58a")
// WHOOP 5.0/MG ("puffin") notify chars — realtime HR rides these as REALTIME_DATA frames, NOT
// the standard 0x2A37 profile. They require an encrypted/bonded link, so they're subscribed
// only AFTER the CLIENT_HELLO confirmed-write bonds (mirrors macOS whoop5NotifyChars). (#17)
internal val WHOOP5_DATA_NOTIFY_CHAR: UUID = UUID.fromString("fd4b0005-cce1-4033-93ce-002d5875f58a")  // data (fragmented)
/** Nobody has said what the strap sends here. */
internal val WHOOP5_UNNAMED_NOTIFY_CHAR: UUID = UUID.fromString("fd4b0007-cce1-4033-93ce-002d5875f58a")
internal val WHOOP5_NOTIFY_CHARS: List<UUID> = listOf(
    UUID.fromString("fd4b0003-cce1-4033-93ce-002d5875f58a"),
    UUID.fromString("fd4b0004-cce1-4033-93ce-002d5875f58a"),
    WHOOP5_DATA_NOTIFY_CHAR,
    WHOOP5_UNNAMED_NOTIFY_CHAR,
)

/** Evaluated for every subscribed channel in the current receipt, including the unnamed channel. */
internal enum class ChannelCoverage { COMPLETE, MISSING, UNRESOLVED }

internal fun coverageAtEnd(channel: UUID, input: com.noop.protocol.Reassembler): ChannelCoverage =
    when {
        channel != DATA_NOTIFY_CHAR && channel != WHOOP5_DATA_NOTIFY_CHAR -> ChannelCoverage.COMPLETE
        input.hasUnheardLoss -> ChannelCoverage.MISSING
        input.noteHalfFrame() -> ChannelCoverage.MISSING
        else -> ChannelCoverage.COMPLETE
    }

/** History body frames and loss markers are admitted strictly from the family's DATA_05 notify channel. */
internal fun isHistoryDataChannel(channel: com.noop.ble.offload.NotifyChannel): Boolean =
    channel == com.noop.ble.offload.NotifyChannel.W4_DATA_05 ||
        channel == com.noop.ble.offload.NotifyChannel.W5_DATA_05

/** Command notify channel (`CMD_03`) admits strictly intact verified history metadata (`49`/`56`), never records/events/wrappers/broken frames. */
internal fun isHistoryCommandChannel(channel: com.noop.ble.offload.NotifyChannel): Boolean =
    channel == com.noop.ble.offload.NotifyChannel.W4_CMD_03 ||
        channel == com.noop.ble.offload.NotifyChannel.W5_CMD_03

// Standard BLE profiles. HR + R-R works UNBONDED; battery is a plain %.
internal val HEART_RATE_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
internal val HEART_RATE_CHAR: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
internal val BATTERY_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
internal val BATTERY_CHAR: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

// Standard Device Information Service — READ-ONLY. Used only to tell a WHOOP MG apart from a
// plain 5.0 (#520); [Whoop5Variant] resolves the serial prefix + hardware-revision string.
// Never written, never subscribed. A WHOOP 4.0 never reads these (see readDisIdentity).
internal val DIS_SERVICE: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
internal val DIS_SERIAL_CHAR: UUID = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
internal val DIS_HW_REV_CHAR: UUID = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")

/** Standard Firmware Revision String. Readable UNBONDED, like the serial and hardware revision
 *  beside it — which is the whole point: a 5/MG that never completes the puffin handshake has no
 *  other firmware source, because the decoded one rides a framed command that needs the bond. */
internal val DIS_FW_REV_CHAR: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")

/** The rest of the Device Information Service, which sits in the SAME service NOOP already reads
 *  the serial, hardware revision and firmware from — and which has simply never been asked for.
 *  All read-only, all standard, and reachable on an unbonded link (a standard 0x2A19 read succeeded
 *  on one in the field), so they cost one round-trip each and can name a strap that will not pair. */
internal val DIS_MANUFACTURER_CHAR: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
internal val DIS_MODEL_NUMBER_CHAR: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
internal val DIS_SW_REV_CHAR: UUID = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")

/** Every DIS characteristic NOOP reads, in ONE place. [noteReadFailure] tested three of them by
 *  name and would have gone silent on the three added beside them — the exact "a refused read is
 *  indistinguishable from one never issued" gap that reporter exists to close. */
internal val DIS_CHARS: Set<UUID> = setOf(
    DIS_SERIAL_CHAR, DIS_HW_REV_CHAR, DIS_FW_REV_CHAR,
    DIS_MANUFACTURER_CHAR, DIS_MODEL_NUMBER_CHAR, DIS_SW_REV_CHAR,
)

/** The order the DIS strings are read in. Any of them may be absent; the walk skips it. */
internal val DIS_READ_ORDER: List<UUID> = listOf(
    DIS_SERIAL_CHAR, DIS_HW_REV_CHAR, DIS_FW_REV_CHAR,
    DIS_MANUFACTURER_CHAR, DIS_MODEL_NUMBER_CHAR, DIS_SW_REV_CHAR,
)

/** The four strings that make an identity read complete: serial, hardware, firmware, model. */
internal val DIS_IDENTITY_CHARS: Set<UUID> = setOf(
    DIS_SERIAL_CHAR, DIS_HW_REV_CHAR, DIS_FW_REV_CHAR, DIS_MODEL_NUMBER_CHAR,
)

// Client Characteristic Configuration Descriptor — written to enable notifications
// (CoreBluetooth does this implicitly via setNotifyValue; Android requires the explicit write).
internal val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** PR #588: after this many CONSECUTIVE involuntary reconnect attempts, drop the scan from the
 *  battery-hungry LOW_LATENCY mode to a lower-power mode. A strap that's genuinely out of range
 *  (left at home, dead battery) would otherwise hold the radio at full power indefinitely while
 *  the capped-exponential [ReconnectBackoff] still fires a scan every up-to-60s. The first few
 *  reconnects stay snappy (LOW_LATENCY) for the common quick-blip drop; only a sustained streak
 *  backs off. A user-driven Connect resets [failedReconnectAttempts] to 0, so the wizard / a manual
 *  reconnect always scans at LOW_LATENCY. */
internal const val SCAN_POWER_BACKOFF_THRESHOLD = 6

/** Pure scan-mode decision (PR #588), unit-testable without a BLE stack. An INVOLUNTARY reconnect
 *  scan past [SCAN_POWER_BACKOFF_THRESHOLD] consecutive attempts uses the lower-power BALANCED
 *  mode; everything below that — and EVERY user-initiated connect, where the streak is 0 — stays
 *  on LOW_LATENCY. The Add-a-WHOOP wizard's present-scan never calls this (it's hard-wired
 *  LOW_LATENCY for a snappy wizard). */
internal fun scanModeForReconnectAttempts(attempts: Int): Int =
    if (attempts >= SCAN_POWER_BACKOFF_THRESHOLD) ScanSettings.SCAN_MODE_BALANCED
    else ScanSettings.SCAN_MODE_LOW_LATENCY

/** #313: escalate a reconnect to PASSIVE (autoConnect=true) by WHY the link is down, not just the
 *  attempt count. A strap the OS still holds ACL-connected — co-resident with the official WHOOP
 *  app — never re-emits the advertisement / connection-complete that autoConnect waits for, so
 *  PASSIVE STALLS it (frozen keep-alive battery poll + stopped offload) no matter how high the
 *  attempt count climbs; only fast DIRECT reconnect recovers it. So keep an ACL-held band on DIRECT;
 *  only a genuinely-out-of-range band (not ACL-held) falls back to PASSIVE past [threshold], where
 *  autoConnect is the correct power-efficient choice (#61). This replaces the old plain
 *  `failedAttempts >= 3` — which #265 kept alive only because a co-resident band usually flaps
 *  through STATE_CONNECTED and zeroes the counter; a band that fails BEFORE STATE_CONNECTED for
 *  [threshold]+ attempts hit the same stall. Pure, so the discrimination is pinned without a BLE
 *  stack (the [scanModeForReconnectAttempts] idiom). */
/** T2-6: GATT_CONN_TIMEOUT (status=8) escalates straight to passive after 1 fast direct attempt
 *  (threshold=2) when not ACL-held, instead of spending 3 direct radio bursts. */
internal const val GATT_CONN_TIMEOUT_STATUS = 8
internal const val PASSIVE_RECONNECT_DEFAULT_THRESHOLD = 3
internal const val PASSIVE_RECONNECT_TIMEOUT_THRESHOLD = 2

/** T2-6: survival dwell before resetting reconnect backoff on a non-ACL-held link (30s).
 *  Co-resident ACL-held links reset immediately (`0L`) to preserve the #173/#313 fix. */
internal const val RECONNECT_BACKOFF_DWELL_MS = 30_000L

internal fun reconnectBackoffResetDelayMs(aclHeld: Boolean): Long =
    if (aclHeld) 0L else RECONNECT_BACKOFF_DWELL_MS

internal fun passiveReconnectDecision(
    failedAttempts: Int,
    aclHeld: Boolean,
    threshold: Int = PASSIVE_RECONNECT_DEFAULT_THRESHOLD,
    status: Int? = null,
): Boolean {
    val effectiveThreshold = if (status == GATT_CONN_TIMEOUT_STATUS) {
        minOf(threshold, PASSIVE_RECONNECT_TIMEOUT_THRESHOLD)
    } else {
        threshold
    }
    return failedAttempts >= effectiveThreshold && !aclHeld
}

/** Pure GATT connection-priority decision (battery, #477), unit-testable without a BLE stack
 *  (the [scanModeForReconnectAttempts] idiom). TWO independent halves, split by risk:
 *   - SAFE (always, once management is on): escalate to HIGH during an offload burst or a
 *     live-HR session. HIGH is a SHORTER interval than BALANCED, so it CANNOT cause a
 *     supervision-timeout drop (it makes the link more robust, not less) and it shortens the
 *     radio-on window - faster sync, net battery win.
 *   - RISKY ([idleThrottleEnabled], default OFF): when idle, drop to LOW_POWER (a LONGER
 *     interval - the real all-day saving, but a too-long interval can drop the link, so it is
 *     opt-in and must be validated on a real strap, #477). When off, idle stays BALANCED -
 *     byte-for-byte today's default.
 *  Android-only by necessity: CoreBluetooth exposes no app-side connection-priority equivalent
 *  (the peripheral proposes the GAP connection parameters, iOS negotiates), so there is no Swift
 *  twin — a deliberate platform divergence, not a parity gap (#477). */
internal fun connectionPriorityFor(
    offloadActive: Boolean,
    liveHrActive: Boolean,
    idleThrottleEnabled: Boolean,
): Int = when {
    offloadActive || liveHrActive -> BluetoothGatt.CONNECTION_PRIORITY_HIGH
    idleThrottleEnabled -> BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
    else -> BluetoothGatt.CONNECTION_PRIORITY_BALANCED
}

/** Bounded 100 Hz work gets HIGH independently of the global experiment. A completed capture
 * only holds it while an offload is actively repairing missing seconds. */
internal fun rawCaptureHighPriority(captureActive: Boolean, backfilling: Boolean, needsRepair: Boolean): Boolean =
    captureActive || (backfilling && needsRepair)

/**
 * The throughput summary for one offload burst (#1007), pure so it is testable without a BLE stack.
 *
 * #477 and #533 ship two levers that should shorten the offload — CONNECTION_PRIORITY_HIGH for the
 * burst, and LE 2M around it — and both default OFF, gated on validation against a real strap. That
 * validation never happened, and this is why: nothing measured the thing they change. The figures in
 * #1007 had to be counted by hand out of a raw capture ("3193 frames / 90 s"), which is not something
 * a reporter can be asked to do twice.
 *
 * Frames rather than records: [offloadFramesThisSession] counts the frames of history (47/49/52/56),
 * which is what the levers actually move, and is the same numerator #1007 measured. A non-positive
 * elapsed yields the count WITHOUT a rate rather than a fabricated one. Locale-fixed so a decimal
 * comma cannot follow the phone language into a log someone pastes into an issue.
 */
internal fun offloadThroughputLine(frames: Int, elapsedMs: Long): String =
    if (elapsedMs <= 0L) "$frames frame(s)"
    else "%d frame(s) in %.1fs (%.1f frame/s)".format(
        java.util.Locale.US, frames, elapsedMs / 1000.0, frames * 1000.0 / elapsedMs)

/**
 * The `reason=` token for a connection-down trace line (#1020), pure so the composition is
 * unit-testable without a BLE stack.
 *
 * A local teardown arrives as GATT status 22 and used to print the bare `localTerminate`, which
 * five different paths of ours produce. [localTeardownOrigin] names which one; `unknown` when the
 * drop was local but no path claimed it, which is itself worth seeing — it means a teardown route
 * exists that is not tagged.
 */
internal fun connectionDownReason(status: Int, localTeardownOrigin: String?): String = when (status) {
    GATT_CONN_TIMEOUT -> "connectionTimeout"
    GATT_CONN_ESTABLISH_TIMEOUT -> "establishTimeout"    // 147: connect request never answered
    GATT_CONN_TERMINATE_LOCAL_HOST -> "localTerminate via=${localTeardownOrigin ?: "unknown"}"
    else -> "status$status"
}

/** #2332: is a link RSSI reading worth recording?
 *
 *  -127..20 dBm is the LE spec's valid range for a read RSSI, and 127 is its reserved "RSSI is not
 *  available". Stashing that sentinel would put an impossibly strong reading on a link that died,
 *  which argues the radio was fine and sends the next reader of the log anywhere but at range. So
 *  the band is the spec's own range, which rejects 127 and any other out-of-spec value a stack
 *  invents, and keeps every reading the spec says is real.
 *
 *  What it does NOT catch, deliberately: a stack that reports "unavailable" as an IN-BAND value.
 *  0 dBm is not reachable on a real link, but the spec permits it, so it is indistinguishable here
 *  from a genuine reading and is kept. Widening the rejection to cover it would start discarding
 *  spec-valid readings on a guess, which is the worse trade for a diagnostic. The age printed
 *  beside the value in the epitaph is what a reader uses to judge a suspicious one.
 *
 *  Pure so the filter is testable without a BLE stack, like [batteryPollDue] beside it. Twin of
 *  the Swift `rssiReadingIsUsable`. */
internal fun rssiReadingIsUsable(rssi: Int): Boolean = rssi in -127..20

/** #battery: is a keep-alive tick due to poll the strap's battery?
 *
 *  Normally every SECOND 30 s tick (~60 s), which is plenty while the charge only creeps downward.
 *  A CHARGING strap is the exception: the value climbs visibly, the user is usually watching it on
 *  the puck, and the window is short and bounded — so poll every tick (~30 s) instead. It costs one
 *  extra read per minute, only while charging, and nothing at all the rest of the time.
 *
 *  The charge state itself rides bit 0 of the BATTERY_LEVEL event, so it is only learned FROM a
 *  poll: docking is still noticed on the ordinary ~60 s cadence, and the faster rate applies from
 *  the next tick onward. Twin of the Swift `BLEManager.batteryPollDue`. */
internal fun batteryPollDue(tick: Int, charging: Boolean): Boolean = charging || tick % 2 == 0

/** T1-2: 5/MG `0x2A19` fallback battery poll cadence at the 30s keep-alive tick.
 *  Pushed `BATTERY_LEVEL(3)` events already report tenths-of-% SoC, mV, and charging roughly every
 *  8 minutes, and `0x2A19` CCCD is subscribed on connect; polling every 60s produced ~742 redundant
 *  GATT reads/22h and masked live-stream stalls. Throttle the fallback poll to 15 min discharging
 *  (30 ticks) / 3 min charging (6 ticks) and skip it whenever a pushed `BATTERY_LEVEL(3)` arrived
 *  within that window. Connect-time one-shot and manual refresh remain immediate. */
internal const val WHOOP5_BATTERY_POLL_TICKS_DISCHARGING = 30
internal const val WHOOP5_BATTERY_POLL_TICKS_CHARGING = 6
internal const val WHOOP5_BATTERY_POLL_WINDOW_DISCHARGING_MS = 900_000L
internal const val WHOOP5_BATTERY_POLL_WINDOW_CHARGING_MS = 180_000L

internal fun whoop5BatteryPollDue(
    tick: Int,
    charging: Boolean,
    nowElapsedMs: Long,
    lastBatteryEventAtMs: Long?,
): Boolean {
    val periodTicks = if (charging) WHOOP5_BATTERY_POLL_TICKS_CHARGING else WHOOP5_BATTERY_POLL_TICKS_DISCHARGING
    if (tick <= 0 || tick % periodTicks != 0) return false
    val freshWindowMs = if (charging) WHOOP5_BATTERY_POLL_WINDOW_CHARGING_MS else WHOOP5_BATTERY_POLL_WINDOW_DISCHARGING_MS
    if (lastBatteryEventAtMs != null && (nowElapsedMs - lastBatteryEventAtMs) in 0L until freshWindowMs) {
        return false
    }
    return true
}

/** T1-2: periodic `readLinkRssi()` cadence at the 30s keep-alive tick.
 *  Connect-time one-shot already reads RSSI at +3s. In normal background wear, read every 10 min
 *  (20 ticks, odd phase `tick % 20 == 19` so it never collides with even battery-poll ticks and
 *  doesn't duplicate the connect-time read at tick 1). When LiveScreen or diagnostic capture /
 *  Test Centre Connection mode is active, keep the 60s odd-tick cadence. */
internal const val RSSI_POLL_TICKS_IDLE = 20
internal const val RSSI_POLL_TICKS_ACTIVE = 2

internal fun rssiPollDue(tick: Int, diagnosticOrLiveView: Boolean): Boolean {
    if (tick <= 0) return false
    return if (diagnosticOrLiveView) tick % RSSI_POLL_TICKS_ACTIVE == 1
    else tick % RSSI_POLL_TICKS_IDLE == RSSI_POLL_TICKS_IDLE - 1
}

/** T1-3: client-side gate for decoding UTF-8 text and mirroring strap `CONSOLE_LOGS` (type 50)
 *  into the strap log. Normal daily wear skips UTF-8 decode + `log("strap: ...")` to avoid
 *  thousands of 8-regex PII scrubs and unbuffered disk syscalls on `goose-ble-gatt`. */
internal fun shouldMirrorConsoleLogs(
    debugLogcat: Boolean,
    captureLogActive: Boolean,
    testCentreActive: Boolean,
): Boolean = debugLogcat || captureLogActive || testCentreActive

/** T1-4: emit raw `GET_DATA_RANGE` hex dumps only on anomalous replies (`Malformed`,
 *  `HeuristicFallback`, `Failed`) or when diagnostic / Test Centre mode is active — never on
 *  routine `Pending` / `Structured` replies. */
internal fun shouldDumpDataRangeRawFrame(
    reply: com.noop.protocol.DataRangeReply.Result,
    debugLogcat: Boolean,
    captureLogActive: Boolean,
    testCentreActive: Boolean,
): Boolean = when (reply) {
    is com.noop.protocol.DataRangeReply.Result.Malformed,
    is com.noop.protocol.DataRangeReply.Result.HeuristicFallback,
    is com.noop.protocol.DataRangeReply.Result.Failed -> true
    is com.noop.protocol.DataRangeReply.Result.Pending,
    is com.noop.protocol.DataRangeReply.Result.Structured ->
        debugLogcat || captureLogActive || testCentreActive
}

/** Pure battery-adaptive gate (#477), unit-testable without a BLE stack. Keyed on the STRAP's
 *  battery (WHOOP/Oura/Fitbit): the lever is ARMED by [thresholdPct] > 0 and engages while the
 *  strap is DISCHARGING at/below [thresholdPct]. The
 *  phone's own Battery Saver deliberately does NOT trigger it — power saving is about the strap's
 *  charge, not the phone's. A charging strap never throttles. The threshold is its own hysteresis
 *  (battery % moves slowly, so a boundary crossing flips at most once per point).
 *
 *  [LiveState.charging] is not purely "is charging" (#1935): on a 5/MG it is also set on pack
 *  ATTACH, so a depleted or badly-seated pack reads true while nothing charges, and this gate then
 *  stays off. The window is bounded — the next BATTERY_LEVEL rewrites the flag from the strap's own
 *  gauge — and the reasoning for accepting that rather than splitting the state is on that field.
 *  Read it before adding a trend check here: making this wait for a rising gauge would delay
 *  throttle release on every honest attach to close an edge that already closes itself. */
internal fun idleThrottleActive(batteryPct: Int, charging: Boolean, thresholdPct: Int): Boolean =
    thresholdPct > 0 && !charging && batteryPct <= thresholdPct

/** #533: whether flipping an experimental link lever from [wasEnabled] to [nowEnabled] must RELEASE
 *  what it changed. Shared by BOTH levers — the connection-priority escalation and the 2M PHY
 *  preference — hence the neutral name; each applies its own release.
 *
 *  ONLY the on→off edge does: both apply-paths early-return once disabled, so without an explicit
 *  release a link left pinned at HIGH (or at 2M) would stay there until the next reconnect — and a
 *  user switching an experiment off *because* it hurt would keep paying for it. Enabling, or
 *  re-applying while already off (every launch on the default), must issue no request at all. */
internal fun releasesOnDisable(wasEnabled: Boolean, nowEnabled: Boolean): Boolean =
    wasEnabled && !nowEnabled

/** #533: the PHY mask to ask the controller for. NOOP has never called `setPreferredPhy`, so every
 *  offload has run on the 1M PHY. LE 2M doubles the symbol rate, which for a bulk transfer means the
 *  SAME bytes spend HALF the air-time — unlike the connection-interval lever above it should cost
 *  LESS radio energy per byte, not more. The two are orthogonal and stack.
 *
 *  Always a MASK INCLUDING 1M, never 2M alone: this is a preference, and leaving 1M in it lets the
 *  controller fall back rather than cling to a 2M link that has gone marginal (2M trades range for
 *  speed). Off → plain 1M, byte-for-byte today's link. The peer still has the final say, and
 *  `onPhyUpdate` reports what was actually negotiated.
 *
 *  Android-only by necessity, exactly like [connectionPriorityFor]: CoreBluetooth exposes no
 *  app-side PHY API — Apple's stack negotiates the PHY itself and gives apps no say — so there is
 *  no Swift twin. A deliberate platform divergence, not a parity gap. (It also makes iOS/macOS a
 *  useful control: their link parameters are chosen for them, so a Mac draining a backlog faster
 *  than Android would show the strap is not the bottleneck.) */
internal fun preferredPhyMask(fastLinkEnabled: Boolean): Int =
    if (fastLinkEnabled) BluetoothDevice.PHY_LE_1M_MASK or BluetoothDevice.PHY_LE_2M_MASK
    else BluetoothDevice.PHY_LE_1M_MASK

/** Human-readable PHY for the strap log (#533). `onPhyUpdate` reports a PHY_LE_* VALUE (1/2/3),
 *  not the *_MASK constants used to request one — don't compare the two. */
internal fun phyLabel(phy: Int): String = when (phy) {
    BluetoothDevice.PHY_LE_1M -> "1M"
    BluetoothDevice.PHY_LE_2M -> "2M"
    BluetoothDevice.PHY_LE_CODED -> "coded"
    else -> "unknown($phy)"
}

/** T1-5: whether [applyPreferredPhy] should request LE 2M on this offload. Skips if the strap or
 *  controller already declined 2M on this connection, or if the link is already on 2M/2M. */
internal fun shouldRequest2mPhy(
    fastLinkPhyEnabled: Boolean,
    phy2mDeclinedThisLink: Boolean,
    negotiatedTxPhy: Int?,
    negotiatedRxPhy: Int?,
): Boolean = fastLinkPhyEnabled &&
    !phy2mDeclinedThisLink &&
    !(negotiatedTxPhy == BluetoothDevice.PHY_LE_2M && negotiatedRxPhy == BluetoothDevice.PHY_LE_2M)

/** T1-5: whether an `onPhyUpdate` callback indicates the strap/controller declined our in-flight
 *  2M request (answered 1M or non-success while a 2M request was pending). */
internal fun didDecline2mPhy(
    phy2mRequestedThisLink: Boolean,
    txPhy: Int,
    status: Int,
): Boolean = phy2mRequestedThisLink &&
    (status != BluetoothGatt.GATT_SUCCESS || txPhy == BluetoothDevice.PHY_LE_1M)

/** T1-5: whether `exitBackfilling()` should release back to 1M. Only issue a release if the link
 *  actually negotiated `PHY_LE_2M` — never ask to drop back to 1M on an already-1M link. */
internal fun shouldRelease2mPhyOnOffloadExit(
    fastLinkPhyEnabled: Boolean,
    negotiatedTxPhy: Int?,
    negotiatedRxPhy: Int?,
): Boolean = fastLinkPhyEnabled &&
    (negotiatedTxPhy == BluetoothDevice.PHY_LE_2M || negotiatedRxPhy == BluetoothDevice.PHY_LE_2M)

/** T1-5 / M3: whether a late `onPhyUpdate` callback arriving AFTER `exitBackfilling()` has already
 *  run must immediately release LE 2M back to 1M so fast offloads never leak 2M into idle. */
internal fun shouldReleaseLate2mPhyUpdate(
    declined: Boolean,
    backfilling: Boolean,
    fastLinkPhyEnabled: Boolean,
    negotiatedTxPhy: Int?,
    negotiatedRxPhy: Int?,
): Boolean = !declined && !backfilling &&
    shouldRelease2mPhyOnOffloadExit(fastLinkPhyEnabled, negotiatedTxPhy, negotiatedRxPhy)

/** T1-5 / L1: offload ledger PHY label preferring the negotiated link PHY when known. */
internal fun offloadPhyLabel(
    negotiatedTxPhy: Int?,
    negotiatedRxPhy: Int?,
    fastLinkPhyEnabled: Boolean,
): String = when {
    negotiatedTxPhy == BluetoothDevice.PHY_LE_2M ||
        negotiatedRxPhy == BluetoothDevice.PHY_LE_2M -> "LE_2M"
    negotiatedTxPhy != null -> "LE_1M"
    fastLinkPhyEnabled -> "LE_2M"
    else -> "LE_1M"
}

/** Stretched periodic-offload interval while the STRAP is low on battery (#477). The offload tick
 *  is a PURE sync timer (the live-stream keep-alive is separate), so stretching it can't affect
 *  link health — worst case is data arriving in slightly larger batches; the strap banks
 *  everything to flash meanwhile, so no data is lost. Left at [LOW_BATTERY_BACKFILL_INTERVAL_MS]
 *  while DISCHARGING at/below [thresholdPct], else the normal [baseMs]. Pure, unit-testable. */
internal fun offloadIntervalMsFor(
    baseMs: Long,
    lowBatteryMs: Long,
    batteryPct: Int,
    charging: Boolean,
    thresholdPct: Int,
): Long = if (idleThrottleActive(batteryPct, charging, thresholdPct)) maxOf(baseMs, lowBatteryMs) else baseMs

/** #battery: pure periodic-offload interval for a 5/MG whose history is known-empty, unit-testable
 *  without a BLE stack. Stretches to the low-battery floor (45 min) regardless of battery %, because
 *  an experimental-history 5/MG banks nothing per pass. Stacks with the BackfillPolicy empty-backoff
 *  (which engages one cycle later, at 3 empties). Twin of iOS `BLEManager.whoop5EmptyHistoryBackfillInterval`. */
internal fun whoop5EmptyHistoryBackfillIntervalMs(baseMs: Long, lowBatteryMs: Long, historyEmpty: Boolean): Long =
    if (historyEmpty) maxOf(baseMs, lowBatteryMs) else baseMs

/** Pure keep/teardown decision for [prepareForPresentScan] (#74), unit-testable without a BLE
 *  stack (the [scanModeForReconnectAttempts] idiom). Keep the live link ONLY when one exists AND
 *  the wizard is scanning the SAME model; Android [WhoopModel] has exactly two members (one per
 *  family), so enum equality IS the family check - do not invent a deviceFamily accessor. */
internal fun shouldKeepLiveConnectionForPresentScan(
    connected: Boolean,
    selected: WhoopModel,
    requested: WhoopModel,
): Boolean = connected && selected == requested

/** Minimum time since the bond-loop pause tripped (or since the last probe) before another
 *  salvage probe may fire (#78 hole-4). 10 minutes: long enough that a still-held strap sees a
 *  handful of bounded attempts per day, short enough that a strap the user freed reconnects on
 *  the next natural app open. Twin of iOS `BLEManager.bondLoopSalvageFloorSeconds`. */
internal const val BOND_LOOP_SALVAGE_FLOOR_MS = LinkController.BOND_LOOP_SALVAGE_FLOOR_MS

/** Pure gate for the one-shot bond-loop salvage probe (#78 hole-4): probe ONLY while the pause is
 *  latched, with no live link, no user teardown in force, and at least
 *  [BOND_LOOP_SALVAGE_FLOOR_MS] since the pause tripped (or since the previous probe re-stamped
 *  it). null ms = no trip timestamp = never probe. Pure so the never-hammer contract is pinned by
 *  unit tests. Twin of iOS `BLEManager.shouldSalvageProbe`. */
internal fun shouldSalvageProbe(
    pausedForBondLoop: Boolean,
    connected: Boolean,
    intentionalDisconnect: Boolean,
    msSincePauseTripped: Long?,
): Boolean = pausedForBondLoop && !connected && !intentionalDisconnect &&
    msSincePauseTripped != null && msSincePauseTripped >= BOND_LOOP_SALVAGE_FLOOR_MS

/**
 * #1539: may the bond-loop pause hand the OS a STANDING connect right now?
 *
 * The pause deliberately stops active rescanning, but it also suppressed the one passive mechanism
 * capable of ending it without the user: [salvageProbeIfBondLoopPaused] runs from
 * onActivityResumed, so a phone in a pocket never reaches it. A strap freed at midnight then stays
 * unclaimed until someone opens the app, which becomes real data loss once the gap outlives the
 * strap's own buffer.
 *
 * A standing connect is the right escape because it is not hammering: connectGatt(autoConnect=true)
 * is one request the OS parks until the strap is reachable, writing nothing to the strap. The floor
 * still applies to REFRESHES, so a reachable strap that keeps refusing cannot spin
 * connect -> refuse -> pause -> connect. A null elapsed time means the pause has only just tripped,
 * which is exactly when the first parked connect must be armed. Twin of the Swift
 * `BLEManager.shouldStandingConnectWhilePaused`.
 */
internal fun shouldStandingConnectWhilePaused(
    pausedForBondLoop: Boolean,
    connected: Boolean,
    intentionalDisconnect: Boolean,
    msSincePauseTripped: Long?,
): Boolean = pausedForBondLoop && !connected && !intentionalDisconnect &&
    (msSincePauseTripped == null || msSincePauseTripped >= BOND_LOOP_SALVAGE_FLOOR_MS)

/** Give up a scan after this long with no strap found, and tell the user why. */
internal const val SCAN_TIMEOUT_MS = 20_000L
/** Rotate to the other WHOOP family after this long with no discovery, in case the persisted
 *  preference went stale after an update/restore. Mirrors macOS scanFallbackDelaySeconds. (PR#195) */
internal const val SCAN_FALLBACK_DELAY_MS = 8_000L

// MARK: Live-persistence cadence.
/**
 * Flush the live buffer after this many frames OR [FLUSH_MAX_INTERVAL_MS], whichever first. Until then each one has a copy on
 * the disk ([com.noop.core.LiveWaiting]).
 */
internal const val FLUSH_MAX_FRAMES = 64
internal const val FLUSH_MAX_INTERVAL_MS = 5_000L

// MARK: Historical-offload timers (ported from BLEManager.swift, same constants).
/** Periodic re-offload of the type-47 store while connected+bonded. 1800s = 30 min (T2-5:
 *  lengthened from 15 min; strap flash holds days of history so zero data loss; manual and
 *  connect syncs remain instant). */
internal const val BACKFILL_INTERVAL_MS = 1_800_000L
/** #477 battery: stretched offload cadence while low on battery (45 min). The strap banks to flash
 *  meanwhile, so this only delays sync (larger batches), never loses data. Gated on the discharging
 *  battery-% threshold; 0 = disabled → always [BACKFILL_INTERVAL_MS]. */
internal const val LOW_BATTERY_BACKFILL_INTERVAL_MS = 2_700_000L

/** Low-refresh cadence (60 min): the user-elected sub-option of Power saving. NOT battery-gated —
 *  once chosen it is the BASE the other levers stretch from, at any strap charge. Same no-loss
 *  property as the lever above: the strap banks to flash and only trims on our ack, so this delays
 *  sync into larger batches, it never drops history. Cadence ONLY — deliberately does not touch the
 *  keep-alive (that tick re-arms realtime and evaluates the stall fuse) or continuous HRV capture
 *  (that is [setPauseCaptureOnPowerSave] / the overnight window). Twin of Swift
 *  `BLEManager.lowRefreshBackfillIntervalSeconds`. */
internal const val LOW_REFRESH_BACKFILL_INTERVAL_MS = 3_600_000L

/** Pure baseline-cadence decision: low refresh swaps the 15-min BASE for the hourly one; every other
 *  lever composes on top with `max`, so a lever can only make the cadence quieter, never restore a
 *  faster one the user asked to slow down. Twin of Swift `BLEManager.baseBackfillInterval`. */
internal fun baseBackfillIntervalMs(lowRefresh: Boolean): Long =
    if (lowRefresh) LOW_REFRESH_BACKFILL_INTERVAL_MS else BACKFILL_INTERVAL_MS
/** How far back the inactivity check reads gravity on each offload completion (4 h comfortably
 *  spans the threshold + re-nudge cadence and a separating Active break for bout continuity). */
internal const val INACTIVITY_LOOKBACK_S = 4 * 3600L
/**
 * Idle watchdog: if no genuine offload frame arrives for this long mid-session, end the
 * session (the durable strap_trim cursor means the next session resumes where we left off).
 * Generous (60s, not 20s) because the type-43 raw flood eats BLE airtime between chunks.
 */
internal const val BACKFILL_IDLE_TIMEOUT_MS = 60_000L
/** Deferral before the first connect-time offload, so SET_CLOCK/GET_DATA_RANGE round-trip first. */
internal const val INITIAL_BACKFILL_DELAY_MS = 1_500L
/** 5/MG fail-open gate: how long to wait for a GET_DATA_RANGE SUCCESS before requesting
 *  history anyway (real hardware sometimes swallows the first range query, #78 fork). */
internal const val DATA_RANGE_GATE_MS = 2_000L
/** Bounded wait for the single post-attempt read-only GET_DATA_RANGE (34) reply (`range_after`). */
internal const val POST_ATTEMPT_DATA_RANGE_TIMEOUT_MS = 2_000L

/** #1635: how long the unbonded probe listens for a COMMAND_RESPONSE to its GET_CLOCK.
 *  Generous next to [DATA_RANGE_GATE_MS] on purpose — a strap that has never held a session may be
 *  slower than one mid-sync, and the cost of waiting is a few seconds on a link that is already
 *  stable, while the cost of asking too early is a false "does not answer" that closes #1635 the
 *  wrong way. */
internal const val UNBONDED_PROBE_REPLY_WAIT_MS = 8_000L

/** Newest link-ledger entries kept in memory (wo-link-wire). */
internal const val LINK_LEDGER_CAP = 256

/** #1635: how long the probe waits between checks while the unbonded DIS chain is still running. */
internal const val UNBONDED_PROBE_DEFER_MS = 1_000L

/** 5/MG zero-frame retry: pause before re-requesting history when a session timed out having
 *  produced nothing (the first request after connect can go entirely unanswered). */
internal const val WHOOP5_HISTORY_RETRY_DELAY_MS = 700L
/** Debounce between a committed backfill chunk and the on-device scoring pass it schedules. */
internal const val POST_BACKFILL_ANALYZE_DELAY_MS = 1_500L
/** #174: window after the last offload frame/HISTORY_COMPLETE during which a type-0x2F frame is
 *  treated as trailing-historical, not live. Mirrors macOS deepPacketLiveCooldownSeconds (10s). */
internal const val DEEP_PACKET_LIVE_COOLDOWN_MS = 10_000L

/** ATT MTU to request on connect. The default 23 caps every notification at 20 payload bytes,
 *  so the historical offload fragments across many notifications (slow, more reassembly). 247
 *  is what the official app requests (and the common BLE max), letting a full type-47 record
 *  ride one packet. Benefits both families' offload. (PR #85, iHateSubscriptions) */
internal const val GATT_MTU = 247
internal const val DISCOVERY_RETRY_DELAY_MS = 1_500L
/** BASE bonded-handshake watchdog window (#50): if no genuine bond lands within this of service
 *  discovery starting, bounce the link rather than sit forever in "finishing secure handshake"
 *  (OnePlus Nord 2 wedged the post-discovery bond/CCCD phase, which had no timeout). 7s comfortably
 *  spans the MTU exchange → discovery → CCCD drain → confirmed bond write on a healthy link. #971:
 *  this is now just the FIRST window — [bondWatchdogBackoff] escalates it per consecutive bounce so
 *  a slower-but-healthy WHOOP 4.0 handshake gets more time before being bounced again. */
internal const val BOND_WATCHDOG_MS = 7_000L

/** How long after an accepted `createBond()` to read the device's bond state directly (#1635).
 *  Long enough that a pairing which started has reached BOND_BONDING, short enough to land while
 *  the link is still up on a strap whose links have historically lasted ~4.8s. */
internal const val EXPLICIT_BOND_POLL_MS = 2_000L
/** OnePlus-only settle delay before the FIRST CCCD descriptor write after service discovery
 *  (#50). The OnePlus Nord 2 GATT stack needs a beat to settle post-discovery; writing the first
 *  descriptor immediately races the still-unsettled stack and the subscribe returns BUSY. ~450ms
 *  is well within the 7s bond watchdog, so it can't cause a bounce. */
internal const val ONEPLUS_CCCD_SETTLE_MS = 450L
/** Dedup window for a spurious duplicate onMtuChanged (#50): a second callback with the SAME mtu
 *  arriving within this of the first is the OnePlus double-MTU bug and is ignored. */
internal const val DUPLICATE_MTU_WINDOW_MS = 1_000L

/** ATT error codes the GATT stack surfaces as `status` when a strap refuses the encrypted bond —
 *  the Android analogue of CoreBluetooth's "Encryption/Authentication is insufficient" error the
 *  iOS #52 path keys on. Equal to BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION/_ENCRYPTION;
 *  pinned here as raw values because the underlying ATT codes are what some stacks pass through. */
internal const val GATT_INSUFFICIENT_AUTHENTICATION = 5    // BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
internal const val GATT_INSUFFICIENT_ENCRYPTION = 15       // BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
/** GATT disconnect `status` for a link-supervision/connection timeout — the Android analogue of
 *  CoreBluetooth's `CBError.connectionTimeout` that the iOS #617 bond-loop detector keys on. The
 *  stack's `GATT_CONN_TIMEOUT` (HCI 0x08). Pinned as a raw value (no public BluetoothGatt const). */
internal const val GATT_CONN_TIMEOUT = 0x08               // GATT_CONN_TIMEOUT (HCI link-supervision timeout)
/** GATT disconnect `status` when the LOCAL host tears the link down — what the stack reports for our
 *  own `gatt.disconnect()`, including the #50/#971 bond-watchdog bounce. 22 / 0x16
 *  (GATT_CONN_TERMINATE_LOCAL_HOST). Distinct from [GATT_CONN_TIMEOUT] (0x08, the strap/link timing
 *  out): a bounce we initiated must NOT be mistaken for the #617 loop's remote timeout. */
internal const val GATT_CONN_TERMINATE_LOCAL_HOST = 0x16  // GATT_CONN_TERMINATE_LOCAL_HOST (local host ended it)
/** GATT disconnect `status` when the connection was never ESTABLISHED at all: `connectGatt` went
 *  out, the strap never answered, and the stack gave up ~30s later. 147 / 0x93, the Android 14+
 *  fine-grained establishment-timeout code (older stacks folded this into the generic 133).
 *  Distinct from [GATT_CONN_TIMEOUT] (0x08, an ESTABLISHED link's supervision timing out): 147
 *  means the link never came up, so no pairing/bond logic ever ran. The tell of a strap whose BLE
 *  firmware wedged (it advertises but refuses connections) — see [EstablishTimeoutTracker]. */
internal const val GATT_CONN_ESTABLISH_TIMEOUT = 0x93     // 147: connection never established (Android 14+)

/** Recovery guidance for the sustained status-147 case ([EstablishTimeoutTracker]): the strap is
 *  advertising nearby but not answering connection requests, which is a wedged strap/phone radio,
 *  NOT a pairing problem — so the fix is charge-kick / radio toggle / phone restart, deliberately
 *  different steps from the re-pair guides. Mirrored into [statusNote] so the existing Live status
 *  surface shows it with no UI change (same two-surface pattern as PAIRING_HINT_TEXT). */
internal const val ESTABLISH_TIMEOUT_HINT_TEXT =
    "NOOP can see your strap, but it isn't answering connection requests, " +
        "so every attempt times out. This usually means the strap's Bluetooth has locked up - " +
        "it's not a pairing problem. To fix it: " +
        "1. Put the strap on its charger for a minute or two, then take it off. " +
        "2. Turn your phone's Bluetooth off and on. " +
        "3. If it still won't connect, restart your phone. " +
        "Your data is safe - the strap keeps recording to its own memory."

/**
 * #982: should this involuntary disconnect feed the #971 bond-watchdog give-up counter? A WHOOP 4.0
 * that reaches STATE_CONNECTED and subscribes but never lands a genuine bond can self-drop (status 0)
 * at ~7s, BEFORE the escalating bond watchdog fires — so [onBondWatchdog]'s recordBounce (which only
 * runs when OUR OWN gatt.disconnect reports GATT_CONN_TERMINATE_LOCAL_HOST) never runs, and the #617
 * [PostBondTimeoutLoopDetector] skips it (never bonded, and status != GATT_CONN_TIMEOUT). Neither
 * give-up counter advances while STATE_CONNECTED keeps zeroing the reconnect backoff, so the connect →
 * subscribe → drop loop runs unbounded and drains the battery (#982). Pulled out as a pure function so
 * the gate is unit-testable without a BLE seam (same shape as [BondWatchdogBackoff]).
 *
 * True ONLY for that case: the link reached STATE_CONNECTED ([wasConnected]) but never bonded
 * ([didBond] false), the drop was involuntary (not [intentionalDisconnect]), it was not the
 * stale-direct-bond scan-fallback ([staleDirectBond]), it was not our OWN localTerminate bounce
 * (already counted by [onBondWatchdog]), and we are not already paused. A healthy strap that bonds on
 * the first connect has didBond == true, so it is never counted and its behaviour is unchanged.
 *
 * [helloSuppressed] excludes the #1635 strap, and it is not optional. Suppression makes `didBond`
 * PERMANENTLY false by design — the handshake is deliberately not being sent — so every ordinary
 * involuntary drop (out of range, radio off, a walk away from the phone) would otherwise look like
 * "connects but never pairs" and march this counter toward a pause. That would undo the suppression
 * a few drops later and hand the user a re-pair guide blaming a stale pairing, for a strap whose
 * unbonded state NOOP chose on purpose. Not-bonding is only evidence of a fault when we were
 * actually trying to bond.
 */
internal fun shouldCountNeverBondedSelfDrop(
    wasConnected: Boolean,
    didBond: Boolean,
    intentionalDisconnect: Boolean,
    staleDirectBond: Boolean,
    status: Int,
    alreadyPausedForBondLoop: Boolean,
    helloSuppressed: Boolean,
): Boolean = wasConnected && !didBond && !intentionalDisconnect && !staleDirectBond &&
    status != GATT_CONN_TERMINATE_LOCAL_HOST && !alreadyPausedForBondLoop && !helloSuppressed

/**
 * #1997: was this link one the strap never spoke on, on a connection the OS was already holding?
 *
 * The OS reports the connection still held ([isStrapAclHeld]) and not a single frame arrived on it.
 *
 * That is the whole claim the guide makes, so it is the whole predicate. An earlier version also
 * required the MTU exchange to have been refused, which was how this inferred a held link BEFORE
 * asking the OS directly. Once the direct signal is required the refusal adds no part of the claim
 * and only narrows when it can fire, which on a branch with no field sighting yet is a cost with
 * no benefit. The MTU refusal still reads as a refusal in the log, where it helps triage. On the reporting device every re-attach looked exactly like this while the
 * one link that negotiated 247 carried traffic, so this is the shape of attaching to a stale
 * connection rather than of a strap declining to pair.
 *
 * This selects the GUIDE, and deliberately does NOT gate the pause. Excluding these links from
 * [shouldCountNeverBondedSelfDrop] was the first shape of this fix and it was wrong: CLIENT_HELLO
 * is 5/MG only, so on the reporter's WHOOP 4.0 nothing else would have bounded the loop, and the
 * connect-drop-retry cycle would have run forever draining both batteries. That is the exact
 * failure #982 exists to prevent. The pause is right; only the explanation was wrong.
 */
internal fun heldLinkWithoutTraffic(aclHeld: Boolean, inboundFrames: Int): Boolean =
    aclHeld && inboundFrames == 0

/** Pure guard for a delayed service-discovery kick. The operation belongs only to the exact
 *  connection that scheduled it, and a temporarily-missing GATT wrapper must not consume the
 *  once-only claim. Kept pure because local JVM tests cannot instantiate BluetoothGatt. */
internal fun serviceDiscoveryAttemptAllowed(
    expectedGeneration: Int,
    currentGeneration: Int,
    isCurrentGatt: Boolean,
    connected: Boolean,
    hasGattOps: Boolean,
): Boolean = expectedGeneration == currentGeneration && isCurrentGatt && connected && hasGattOps

/** Consecutive bond refusals on the pinned strap before handing the pin off to a different,
 *  live-bonding strap (#52). 3 (not 1): a single "insufficient" can be a transient just-works
 *  race; three in a row on the pin while ANOTHER strap bonds fine is an unrecoverable stale pin.
 *  Mirrors the iOS `pinBondRefusalLimit`. */
internal const val PIN_BOND_REFUSAL_LIMIT = 3

/** Encrypted-bond refusals before the pairing hint shows (#78). 2 (not 1): a single "insufficient"
 *  can be a transient just-works race, but two in a row means the strap is genuinely still bonded
 *  to another app. Mirrors the iOS BLEManager streak>=2 gate. */
internal const val BOND_REFUSAL_HINT_THRESHOLD = 2

/** Concrete pairing-mode guidance for a WHOOP 5/MG that keeps refusing the encrypted bond because
 *  it's still bonded to the official WHOOP app (#78). Plain, country-neutral wording; Android
 *  settings path. Parity with the macOS pairingHint text. */
internal const val PAIRING_HINT_TEXT =
    "Your WHOOP won't pair. It is likely still held by the official WHOOP app, or this phone keeps an old pairing. To fix it: " +
        "1. Close the official WHOOP app (or turn off Bluetooth on that phone). " +
        "2. Hold or tap the band until its LEDs flash blue (pairing mode). " +
        "3. Open Settings > Bluetooth, find your WHOOP, and choose Forget This Device. " +
        "Then come back and tap Connect."

/** 5/MG raw-capture file (app filesDir; shared via Settings → "Share 5/MG capture"). */
internal const val WHOOP5_CAPTURE_FILE = "whoop5-backfill-capture.jsonl"
internal const val WHOOP5_EVENT_LOG_FILE = "whoop5-events.jsonl"
// EVENT frames are ~40–120 B of hex each, a few KB per day of wear — 5 MB is years.
internal const val WHOOP5_EVENT_LOG_MAX_BYTES = 5L * 1024 * 1024

/** #1121 detailed-capture: opt-in rolling mirror of the strap log to an on-device file (adb-like,
 *  but no computer). Shared via Test Centre → "Share captured log". */
internal const val CAPTURE_LOG_FILE = "noop-capture-log.txt"
// ~8 MB current + one rolled generation (.1) ≈ a full day even through heavy offload bursts.
internal const val CAPTURE_LOG_MAX_BYTES = 8L * 1024 * 1024

/** High-rate R22 deep-buffer research log (#423) — the big type-0x2F buffers (1244/2140 B) that
 *  carry tens-of-Hz motion/optical, kept raw in their own file so they survive long enough to
 *  reverse. The 2140-B buffers are ~4.3 KB of hex and arrive in bursts, so a bigger cap than the
 *  EVENT log: 60 MB live (~a few hours of accumulated bursts), rotation bounds disk at ~120 MB. */
internal const val WHOOP5_DEEPBUFFER_FILE = "whoop5-deepbuffers.jsonl"
internal const val WHOOP5_DEEPBUFFER_MAX_BYTES = 60L * 1024 * 1024

/** WHOOP 5/MG inner-record type byte for EVENT frames (type 48). The inner record starts at
 *  offset 8 ([type][seq][cmd][data…]) — the SAME position [isOffloadFrame]/R22-telemetry index
 *  and the Interpreter reads the canonical type name from. */
internal const val WHOOP5_EVENT_TYPE = 0x30
internal const val WHOOP5_INNER_RECORD_OFFSET = 8

/**
 * Pure predicate: is [frame] a WHOOP 5/MG EVENT (type 48 / 0x30) frame? A reassembled frame's
 * inner-record type byte sits at offset 8, so this needs `size > 8` before indexing. Extracted
 * from [writeWhoop5EventLogIfEvent] so the offset-8 magic number is unit-testable without a strap
 * (BLE paths otherwise have no test). Byte-identical to the Swift twin `PuffinEventLog.isEventFrame`.
 */
internal fun isWhoop5EventFrame(frame: ByteArray): Boolean =
    frame.size > WHOOP5_INNER_RECORD_OFFSET &&
        (frame[WHOOP5_INNER_RECORD_OFFSET].toInt() and 0xFF) == WHOOP5_EVENT_TYPE
/** Rotation threshold (~10 MB) and absolute per-file line cap (a full overnight offload is
 *  ~28k frames; 40k leaves headroom — his fork's 20k truncated real sessions, #78 fork). */
internal const val WHOOP5_CAPTURE_MAX_BYTES = 10L * 1024 * 1024
internal const val WHOOP5_CAPTURE_MAX_LINES = 40_000

/** Live-gesture freshness window (seconds). A DOUBLE_TAP / WRIST_* event only updates live state
 *  if its event_timestamp is within this of wall-now, so a *replayed historical* gesture during a
 *  backfill offload is ignored. Port of Swift FrameRouter.liveGestureWindowSeconds (#69). */
internal const val LIVE_GESTURE_WINDOW_SECONDS = 45L

// MARK: Live-stream keep-alive (port of BLEManager.keepAlive*). The WHOOP firmware lets the
// realtime HR stream lapse if it isn't re-armed, so a stuck-on-stale HR that only a manual
// disconnect/reconnect fixes is really a missing keep-alive. We re-arm + poll battery every
// 30s, and bounce a truly silent link after 120s (the auto version of disconnect+reconnect).
internal const val KEEPALIVE_INTERVAL_MS = 30_000L
/** Delay after the 5/MG connect handshake before the first battery read (0x2A19), so it does not
 *  race the clock writes on a slow stack while still populating the ring within a couple of seconds
 *  of connect. */
internal const val BATTERY_ON_CONNECT_DELAY_MS = 1_500L

/** Private prefs holding one advertised-name hash per device key (see [noteAdvertisedName]). */
internal const val LINK_IDENTITY_PREFS = "noop_link_identity"

/** How many recent link rows the Strap Hub looks back through for the last firmware change. */
internal const val IDENTITY_CHANGE_LOOKBACK = 200
/** No inbound data for this long ⇒ the link/stream stalled; bounce it to resume streaming. */
internal const val KEEPALIVE_STALL_MS = 120_000L
/** #580: longer stall fuse for a known history-empty 5/MG. Live HR over 0x2A37 keeps the link alive
 *  but can lull >120s (off-wrist / resting) while the empty offload leaves the data channel quiet,
 *  so the tight 120s rule bounced a healthy link every ~2 min. 10 min stops the thrash. */
internal const val KEEPALIVE_STALL_5MG_EMPTY_MS = 600_000L
/** Stream gone quiet this long (but not yet stall) ⇒ re-subscribe in case a CCCD silently dropped. */
internal const val KEEPALIVE_QUIET_MS = 45_000L

/**
 * #1865: how long live HR may be absent, while we believe the stream is armed, before a 5/MG gets
 * one re-arm.
 *
 * Sits between the 45 s quiet threshold and the 600 s bounce fuse on purpose. The 0x2A37 profile
 * genuinely lulls at rest — that lull is why #1414 widened the fuse to 10 minutes — so a shorter
 * value would re-arm a perfectly healthy stream, while waiting for the fuse means never recovering
 * at all: the fuse watches ANY inbound data, and a strap answering battery polls never trips it.
 */
internal const val REALTIME_HR_STALL_MS = 300_000L

// A CCCD write can transiently return BUSY if the stack slot hasn't freed yet, so the same
// subscribe is retried a few times before it is given up rather than dropping the stream. The
// budget and the escalating delay live in [CccdDrainPolicy], per characteristic and unit-tested:
// as two constants here they were spent by all four puffin characteristics between them.

/** A command write can transiently return BUSY on a stricter stack (notably Android 13+, and
 *  worst on Android 16) when the previous write hasn't physically completed. Retry the SAME
 *  frame a few times (short backoff) instead of dropping it — a dropped TOGGLE_REALTIME_HR /
 *  SET_CLOCK / offload-ack silently breaks live HR, the clock, or the backfill (issue #77). */
// Base backoff; the per-frame delay ESCALATES (× attempt) so a sustained-BUSY stack — a Pixel 7
// on Android 16 logged ~56 busy retries + a few hard drops in 10 min (#77) — gets progressively
// more time to clear instead of burning the whole budget in ~70ms.
internal const val WRITE_RETRY_DELAY_MS = 12L
internal const val MAX_WRITE_RETRIES = 12
/** An unanswered confirmed write retires its GATT at this deadline. */
internal const val WRITE_RESPONSE_WATCHDOG_MS = GattQueue.TIMEOUT_MS
/** Delay before reading link RSSI after connect — past the bond/MTU/discovery handshake so the
 *  read can't occupy the single GATT op slot the critical setup commands need. Diagnostic only.
 *  (PR #241, ryanbr.) */
internal const val RSSI_READ_DELAY_MS = 3000L

/**
 * Whether an intact frame that comes while a sync runs belongs to the block that is open, by its type. The answers to commands and
 * the live streams do not. Everything else does, also a type that nobody has mapped: the strap may free it with the block, and the
 * END counts it. The same rule as `belongsToSync` in the core, which also takes a broken frame ([canBeAnyType] says that here).
 *
 * The type stands at byte 8 on a WHOOP 5/MG and at byte 4 on a 4.0 (#78).
 */
internal fun isOffloadFrame(frame: ByteArray, family: DeviceFamily): Boolean {
    val typeIndex = if (family == DeviceFamily.WHOOP5) 8 else 4
    if (frame.size <= typeIndex) return false
    return when (frame[typeIndex].toInt() and 0xFF) {
        35, 36, 37, 38 -> false       // commands and their answers
        40, 41, 43, 51 -> false       // live heart rate, steps, raw data and motion
        else -> true
    }
}

/**
 * Whether a frame arriving on `DATA_NOTIFY_CHAR` (`W4_DATA_05` / `W5_DATA_05`) during a sync
 * failed integrity verification (CRC, length, framing, or disallowed routing — excluding only
 * intact verified frames and wire-valid WHOOP 5 history body frames on `W5_DATA_05`).
 *
 * Evaluated BEFORE excluding intact commands/live by raw type so a corrupt or unfamiliar-routing
 * `DATA_05` frame claiming type `36`/`40`/`49`/`56` routes to `BROKEN` (0 ACKs) instead of being
 * silently bypassed. Type `47` still enters history unconditionally via [isOffloadFrame] so its
 * CRC check stays off the GATT binder thread.
 */
internal fun canBeAnyType(frame: ByteArray, family: DeviceFamily): Boolean {
    if (com.noop.protocol.HistoryMetadata.rawType(frame, family) == com.noop.protocol.PacketType.HISTORICAL_DATA.rawValue) {
        return false
    }
    if (com.noop.protocol.Framing.verifyFrame(frame, family).ok) return false
    if (family == DeviceFamily.WHOOP5 && com.noop.protocol.Framing.isWireValidWhoop5HistoryBodyFrame(frame, family)) {
        return false
    }
    return true
}

/**
 * Pure predicate for `MG-F03`: returns `true` ONLY when [frame] is a CRC-verified WHOOP 5
 * `COMMAND_RESPONSE` (`0x24`) to `SET_CONFIG` (`120`) with explicit `SUCCESS` status byte
 * (`0x01`), received while an R22 enable sequence is actively in flight and no disable run
 * is active. Rejected/error/pending/unsupported responses and unrelated `SET_CONFIG` writes
 * return `false` and must NEVER increment `r22FlagsAccepted`.
 */
internal fun isAcceptedR22EnableResponse(
    frame: ByteArray,
    enableInFlight: Boolean,
    disableActive: Boolean,
    expectedSeq: Int? = null,
): Boolean {
    if (!enableInFlight || disableActive) return false
    if (frame.size < 17) return false
    if (!Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok) return false
    val type = frame[8].toInt() and 0xFF
    val cmd = frame[10].toInt() and 0xFF
    val echoedSeq = frame[11].toInt() and 0xFF
    val status = frame[12].toInt() and 0xFF
    if (expectedSeq != null && echoedSeq != (expectedSeq and 0xFF)) return false
    return type == 0x24 && cmd == CommandNumber.SET_CONFIG.rawValue && status == 0x01
}

/**
 * The gate every offload kick passes through: a sync may start ONLY when the link is up
 * ([connected]), the command channel is usable ([bonded]), and no offload is already running
 * ([backfilling]). Extracted as a pure predicate so the auto-kick, the 900s periodic timer,
 * and the manual "Sync now" button (#93) can't drift apart, and so the no-op behaviour is
 * unit-testable without a live GATT stack. Mirrors the `requestSync` guard in BLEManager.swift.
 */
/** Eligibility for history follow-ups (auto-continue, the 5/MG zero-frame retry): the same link fact
 *  [requestSync] gates on, so a refused-hello 5/MG link with HR flowing keeps draining. Not a send gate. */
internal fun historyLinkUp(s: LiveState): Boolean = s.connected && s.linkEstablished

internal fun canRequestSync(connected: Boolean, bonded: Boolean, backfilling: Boolean): Boolean =
    connected && bonded && !backfilling

/**
 * The mirror gate for stopping one: an abort is only meaningful while an offload is actually
 * running. Pure for the same reason as [canRequestSync] — the menu's visibility and the
 * client's own guard must not drift apart, and neither needs a live GATT stack to test.
 *
 * Note it does NOT require [connected]. A user can abort a session whose link has already
 * dropped; there is simply no opcode to send, and the local teardown is the whole point.
 */
internal fun canAbortSync(backfilling: Boolean): Boolean = backfilling

/**
 * #314: should a Throwable that escaped a raw GATT call trigger a full link teardown?
 *
 * Once the OS Bluetooth radio is turned off mid-link the binder dies, and `BluetoothGatt`'s
 * write/read/descriptor/mtu/discover calls throw `android.os.DeadObjectException` (an unchecked
 * `RuntimeException`); we also see `IllegalStateException` (adapter off) and `SecurityException`
 * (permission revoked). ALL of these mean the link is unusable, so the honest answer is always
 * `true` — there is no recoverable GATT throw. Kept as a pure, instance-free predicate so the
 * catch policy in [safeGatt] is unit-testable without a live GATT stack (the actual call sites
 * need a real binder, which the unit harness has no way to fake). The named types are documented
 * here because they are the ones observed in #314 and the prompt's required catch set.
 */
internal fun shouldTeardownOnGattThrow(t: Throwable): Boolean = when (t) {
    is android.os.DeadObjectException,   // binder died — the #314 crash
    is IllegalStateException,            // adapter/stack in a bad state
    is SecurityException,                // BLUETOOTH_CONNECT revoked mid-link
    -> true
    // Any other RuntimeException out of a GATT call is equally unrecoverable: there is no path
    // where continuing to drive a throwing GATT is correct, so tear down rather than crash.
    else -> true
}

/**
 * #312: when the write queue DROPS a frame after [MAX_WRITE_RETRIES] busy-retries, should the
 * realtime stream be re-armed? True ONLY for [CommandNumber.TOGGLE_REALTIME_HR] — that write enables
 * live R-R (→ HRV / Autonomic), and reconcileRealtime latched `realtimeArmed` optimistically when it
 * queued the write, so a silent drop leaves R-R off with no re-send (plain HR keeps flowing on the
 * standard 0x2A37 profile — the exact #312 symptom on a 5/MG whose toggle lost a GATT-write race).
 * Every other dropped frame (haptics, offload-ack, clock, …) has its own recovery and must NOT poke
 * the realtime latch. Pure + instance-free so the unit harness can pin it without a live GATT stack.
 */
/**
 * #791: name an Android 13+ write-refusal code for the strap log.
 *
 * The distinction that matters is `ERROR_GATT_WRITE_REQUEST_BUSY` (201), documented as the write not
 * having been initiated and therefore safe to retry, versus anything else. A reporter's captures show
 * a refused write being delivered anyway and the retry duplicating it, so which code the stack
 * returned is the evidence that separates "safe retry" from "we just sent it twice".
 *
 * Literal codes rather than `BluetoothStatusCodes` constants: these are compile-time-inlined API 33
 * values, and spelling them out keeps this readable in a log review and buildable on any compileSdk.
 */
/**
 * #791: may a write-completion callback cancel the BUSY-retry currently held?
 *
 * Yes exactly when a frame is held for retry and the completion is for a command-channel write. A
 * completion for a frame the stack claimed to refuse proves the refusal was wrong and the frame went
 * out, so repeating it delivers the same command to the strap twice — the reported symptom, where one
 * GET_DATA_RANGE drew three responses carrying one unchanged origin-seq echo.
 *
 * `pendingRetry` is non-null only when the most recent DRAINED write returned BUSY, and the drain
 * never starts a write while one is in flight — so within the drain there is no other outstanding
 * command-channel write this completion could belong to. A frame the stack truly refused produces no
 * completion at all, leaving its retry to fire, so the #77/#312 protection against a silently dropped
 * TOGGLE_REALTIME_HR / SET_CLOCK / offload-ack is untouched.
 *
 * [writeBondFrame] is the exception that forces the third argument: it writes to the same
 * characteristic DELIBERATELY outside the queue, so its completion is not evidence about the held
 * frame. Acting on it would cancel a retry for a frame that never went out — turning the duplicate
 * this fixes into the silent loss #77/#312 is about, which is strictly worse. Excluded explicitly.
 *
 * Accepted writes of either type retain their own callback slot. Only a completion arriving
 * with a held BUSY retry and no outstanding write can be evidence about that retry.
 */
internal fun shouldCancelBusyRetryOnCompletion(
    writtenChar: UUID?,
    hasFrameHeldForRetry: Boolean,
    isBondWriteCompletion: Boolean,
): Boolean =
    hasFrameHeldForRetry &&
        !isBondWriteCompletion &&
        (writtenChar == CMD_WRITE_CHAR || writtenChar == WHOOP5_CMD_WRITE_CHAR)

internal fun writeStatusLabel(status: Int?): String = when (status) {
    null -> "status=n/a(legacy-api)"
    0 -> "status=SUCCESS(0)"          // BluetoothStatusCodes.SUCCESS — should not reach the busy path
    1 -> "status=ERROR_BLUETOOTH_NOT_ENABLED(1)"
    2 -> "status=ERROR_BLUETOOTH_NOT_ALLOWED(2)"
    3 -> "status=ERROR_DEVICE_NOT_BONDED(3)"
    6 -> "status=ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION(6)"
    9 -> "status=ERROR_PROFILE_SERVICE_NOT_BOUND(9)"
    200 -> "status=ERROR_GATT_WRITE_NOT_ALLOWED(200)"
    201 -> "status=ERROR_GATT_WRITE_REQUEST_BUSY(201)"
    else -> "status=$status"
}

/**
 * #1865: whether a 5/MG's realtime stream looks LAPSED and should get its one re-arm.
 *
 * Pure so the decision is testable — `keepAliveFire` itself needs a live GATT link, which is why
 * the drop-recovery decision next door was extracted the same way.
 *
 * Every clause earns its place:
 *  - `wantsRealtime`: never arm a stream nobody asked for.
 *  - `realtimeArmed`: if we do NOT believe it is armed, `reconcileRealtime` has a real edge and
 *    sends the toggle itself. This path exists only for the case it cannot see.
 *  - `!reArmedSinceHr`: one write per stall episode, not one per 30 s tick.
 *  - the threshold: the 0x2A37 profile legitimately lulls at rest, so this must sit well past a
 *    normal quiet spell.
 */
internal fun shouldReArmLapsedRealtime(
    wantsRealtime: Boolean,
    realtimeArmed: Boolean,
    reArmedSinceHr: Boolean,
    hrSilentMs: Long,
    stallMs: Long = REALTIME_HR_STALL_MS,
): Boolean = wantsRealtime && realtimeArmed && !reArmedSinceHr && hrSilentMs > stallMs

internal fun shouldReArmRealtimeAfterDrop(droppedCmd: CommandNumber?): Boolean =
    droppedCmd == CommandNumber.TOGGLE_REALTIME_HR

/**
 * The LiveState the teardown path publishes after the link drops (#314). Pure model of the
 * `connected = false` + biometrics-cleared transition so a test can assert the UI flips to
 * disconnected without a live instance. Mirrors what `handleDisconnect` applies via
 * `LiveState.linkEnded().copy(...)`.
 */
internal fun disconnectedLiveState(previous: LiveState): LiveState =
    previous.linkEnded().copy(
        bonded = false, encryptedBond = false, hrLinked = false,
        backfilling = false, syncChunksThisSession = 0, decodedChunksThisSession = 0, charging = null,
        // Stale firmware/layout readouts must not outlive the dropped link.
        strapFirmware = null, historyLayoutVersion = null,
        // #689/#815: the backlog sample is "at connect" by definition, so it must not survive the
        // link it was taken on — a stale figure under a fresh connection would be a plain lie.
        pagesBehindAtConnect = null,
        backlogAtConnect = null,
        // #612: the display flag only, not the underlying emptySyncTracker streak (that counter
        // deliberately survives a reconnect, unchanged existing behaviour).
        sustainedEmptyOffload = false,
    )

/**
 * PR #568: should a BATTERY_LEVEL event drive the LIVE charging pill? The old code gated on a 45s
 * event-timestamp freshness window, which suppressed the bolt for the first ~45s of every connect
 * on a strap with a stale RTC. The only thing we must still exclude is a HISTORICAL BATTERY_LEVEL
 * replayed mid-backfill — i.e. an offload frame. So the rule is simply "not a replayed offload
 * frame", matching iOS, where the offload path never reaches the live router. Pure so it's
 * unit-testable without a live GATT stack.
 */
internal fun shouldApplyChargingFromBatteryEvent(replayedOffload: Boolean): Boolean = !replayedOffload

/**
 * PR #577: is this EVENT string a PHYSICAL GESTURE (double-tap / wrist on/off)? Gestures take the
 * freshness-gated gesture branch; everything else (BLE_BONDED, BATTERY_LEVEL, and crucially
 * STRAP_DRIVEN_ALARM_EXECUTED=57) takes the non-gesture branch. Pure so the routing can be tested
 * without a live GATT stack. Event strings are "NAME(rawValue)" (Schema.enumName), so prefix-match.
 */
internal fun isGestureEvent(event: String): Boolean =
    event.startsWith("DOUBLE_TAP") ||
        event.startsWith("WRIST_ON") || event.startsWith("WRIST_OFF")

/**
 * PR #577: should this EVENT fire the smart-alarm re-arm (onSmartAlarmFired)? True ONLY for a LIVE
 * STRAP_DRIVEN_ALARM_EXECUTED (event 57) — a HISTORICAL one replayed mid-backfill ([replayedOffload])
 * must not spuriously re-arm. Event 57 is NOT a gesture ([isGestureEvent] returns false for it), so it
 * is dispatched from the NON-gesture branch; the bug this fixes is a half-port that placed the case
 * inside the gesture `when`, where it could never fire. Pure → unit-testable without a live GATT.
 */
internal fun smartAlarmFiredForEvent(event: String, replayedOffload: Boolean): Boolean =
    event.startsWith("STRAP_DRIVEN_ALARM_EXECUTED") && !replayedOffload

/**
 * H3 (#520): the LiveState the device-remove RELEASE publishes — the link fully dropped + every
 * stale live readout cleared, so a removed strap can't keep showing live HR / a bond / a charging
 * pill. Pure model of what [releaseStrap] applies, so a test can assert the released state without a
 * live instance. Mirrors iOS forgetDevice's state clears.
 */
internal fun releasedLiveState(previous: LiveState): LiveState =
    previous.linkEnded().copy(
        bonded = false, encryptedBond = false, hrLinked = false,
        charging = null, strapFirmware = null, historyLayoutVersion = null,
        pagesBehindAtConnect = null, backlogAtConnect = null,
        pairingHint = null, scanning = false,
        statusNote = null,
        // Pack readout dies with the link, the same rule as [charging]: a card still showing
        // "Pack 56.9%" for a strap we are no longer talking to is a stale reading, not a stale
        // pill. This clear is also why no expiry timer is needed — the only way to miss a pack
        // removal is to be disconnected for it, and reconnecting starts from null either way.
        // Event 109 re-establishes the reading within a couple of minutes if a pack is still on.
        packSocPct = null,
    )

/** #1466: did this offload hand over anything at all? Acked chunks, persisted rows, or deep packets.
 *
 *  Deliberately NOT a frame count, and deliberately NOT the neighbouring [bankedThisOffload] used by
 *  the 5/MG empty-offload tracker — that one counts offload FRAMES, and a stalled session still
 *  receives frames: three in one field log ran 66–109s and took 42, 51 and 59 frames while banking
 *  ZERO rows. Reusing it here would silence the "strap went quiet" banner on exactly the sessions it
 *  exists for. Twin of the Swift `offloadBankedAnything`; both platforms must answer this the same
 *  way or one of them goes quiet on a real stall. */
internal fun offloadBankedAnything(chunks: Int, rows: Int, deepPackets: Int): Boolean =
    chunks > 0 || rows > 0 || deepPackets > 0

/** #1466: the banner (if any) for an offload that ended on the idle TIMEOUT rather than
 *  HISTORY_COMPLETE, for a non-5/MG strap. Pure so the decision is unit-testable — the surrounding
 *  method is a long side-effecting BLE callback.
 *
 *  A WHOOP 4.0 routinely ends a full, successful night this way: a field log shows a session
 *  banking 17,205 rows across a night and still exiting `reason=timeout`. So "the strap went quiet"
 *  is only honest when the offload handed over NOTHING; saying it after a productive sync reports a
 *  success as a failure, and teaches the user to ignore the banner that matters when a sync really
 *  does stall.
 *
 *  A future-dated clock still wins: it names a cause and a remedy, and #324/#928 showed that strap
 *  times out precisely BECAUSE of the bad clock. Twin of the Swift `timeoutSyncError`. */
internal fun timeoutSyncError(futureClockBanner: String?, bankedThisOffload: Boolean): String? =
    futureClockBanner
        ?: if (bankedThisOffload) null
        else "Sync interrupted - the strap went quiet. It will retry on the next sync."

/** What the strap page says of a 5/MG that stays connected and sent no history several times in a row (strap-51). */
internal fun whoop5NoHistoryLine(empty: Boolean): String? =
    "The strap is connected and sent no history. Goose asks for it again.".takeIf { empty }

/** What the strap page says of a sync that the phone could not store. It holds back everything after it (strap-127). The iPhone's words. */
internal const val SYNC_NOT_STORED = "The phone could not store the history. Free some space and sync again."

/** And of one that came to its end with something still on the strap. The iPhone's words. */
internal const val SYNC_NOT_WHOLE =
    "Part of the history did not arrive whole. The strap still has it, and Goose asks for it again at the next sync."

/**
 * Pure classification of a COMPLETED (HISTORY_COMPLETE) offload, extracted from exitBackfilling
 * so it's unit-testable without a live GATT stack. Mirrors Swift
 * `BLEManager.classifyCompletedOffload`.
 *  - first  = bankedSensorRecords: the strap handed over real sensor records (decoded this pass
 *    OR rows persisted) — its clock is banking to flash.
 *  - second = bankedNothing (#77/#120/#214): the offload completed but banked NO sensor records,
 *    in EITHER shape — console-only across ≥3 diagnostic chunks, OR a near-empty metadata-only
 *    completion (zero rows persisted) with fewer than 3 console frames. The #214 broadening is
 *    the `rowsPersisted == 0` arm; before it a metadata-only completion slipped through silently.
 *    The sustained-streak gate (EmptySyncTracker) still decides whether the banner fires.
 */
internal fun classifyCompletedOffload(
    decodedChunks: Int,
    consoleChunks: Int,
    rowsPersisted: Int,
): Pair<Boolean, Boolean> {
    val bankedSensorRecords = decodedChunks > 0 || rowsPersisted > 0
    val bankedNothing = !bankedSensorRecords && (consoleChunks >= 3 || rowsPersisted == 0)
    return Pair(bankedSensorRecords, bankedNothing)
}

/**
 * Newest plausible-unix marker in a GET_DATA_RANGE response = the strap's newest stored
 * record. Mirrors Swift `BLEManager.dataRangeNewestUnix`: scan u32 LE words in the response
 * body (starts at frame[7], after [type,seq,cmd]), keep those in the unix range, return max.
 */
// #286 follow-up: delegate to the pure, twin-tested com.noop.protocol.DataRange (byte-identical to
// Swift WhoopProtocol.DataRange) so this parity-critical read — it gates auto-sync via
// isFutureDatedNewest → BackfillPolicy — is CI-pinned on BOTH platforms. Thin wrapper so existing
// call sites + DataRangeScanTest are unchanged.
internal fun dataRangeNewestUnix(
    frame: ByteArray,
    wallNowUnix: Long = System.currentTimeMillis() / 1000L,
): Long? = com.noop.protocol.DataRange.newestUnix(frame, wallNowUnix, AUTO_CONTINUE_FUTURE_SKEW_SECONDS)

/** OLDEST plausible record timestamp in a GET_DATA_RANGE frame — the start of the strap's stored
 *  history. Same scan as [dataRangeNewestUnix] but keeps the minimum, so one connect can report the
 *  full banked SPAN (oldest…newest) = the backlog DEPTH a deep oldest-first drain must cover before
 *  recent nights land (#364). Mirrors Swift `BLEManager.dataRangeOldestUnix`. */
// #286 follow-up: delegate to the pure, twin-tested com.noop.protocol.DataRange (byte-identical Swift).
internal fun dataRangeOldestUnix(frame: ByteArray): Long? = com.noop.protocol.DataRange.oldestUnix(frame)

/** #364 auto-continue cap: consecutive immediate re-kicks per connection before falling back to
 *  the 900s periodic timer. Guards 1-3 in [shouldAutoContinue] (healthy link, genuine backlog,
 *  advancing trim, plus the #928/#1012 future-clock exclusion) already stop the pathological cases;
 *  this cap is only the backstop against a strap that advances its trim but never advances OUR
 *  frontier (a data-shape spin). #533: at 6, a WELL-BEHAVED deep backlog hit the cap and got
 *  throttled to the 15-min floor mid-drain (~9s bursts, 15-20 min apart, 95% waiting), so recent
 *  nights landed hours after waking (which surfaced as a false sleep-detection bug in #515). Raised
 *  so a typical deep backlog drains in ONE connection: 24 productive passes (~10-15s each) ≈ a few
 *  minutes of back-to-back draining; the ~24-min backstop only ever bites the rare data-shape spin.
 *  Mirrors Swift BackfillContinuation.defaultMaxAutoContinues. TUNABLE — needs on-strap validation. */
/** #592: sentinel value of [extendedBatteryProbe] between sending the probe and its reply landing. */
internal const val WAITING_EXTENDED_BATTERY_PROBE = "__waiting__"

/** #592: how long to wait for a probe COMMAND_RESPONSE before treating silence as "no reply". */
internal const val EXTENDED_BATTERY_PROBE_TIMEOUT_MS = 8_000L

/** #592: persisted previous extended-battery payload hex, so a new capture can diff against it. */
internal const val KEY_592_PREV_PAYLOAD = "noop.592.prevPayload"

/**
 * #592: format a GET_EXTENDED_BATTERY_INFO COMMAND_RESPONSE into a clean, readable, copyable report
 * (verdict, full raw hex, an offset-labelled payload hex grid, the decoded voltage, and a per-byte
 * diff vs [prevPayloadHex]). Pure + deterministic so it's unit-tested without a strap. Returns the
 * display text and the payload hex to persist for the next capture's diff (null when there's no
 * decodable payload). [cmdOff] is the response-command byte offset (6 on WHOOP4, 10 on 5/MG); the
 * 4-byte CRC32 trailer both families carry is excluded from the payload.
 */
internal fun formatExtendedBatteryProbe(
    frame: ByteArray,
    cmdOff: Int,
    isWhoop5: Boolean,
    prevPayloadHex: String?,
): Pair<String, String?> {
    val fam = if (isWhoop5) "WHOOP 5/MG" else "WHOOP 4.0"
    val payStart = cmdOff + 1
    val payEnd = frame.size - 4
    val hasPayload = payEnd > payStart
    val pay = if (hasPayload) frame.copyOfRange(payStart, payEnd) else ByteArray(0)

    // 5/MG replies carry an explicit result code @12 (0 FAILURE / 1 SUCCESS / 2 PENDING /
    // 3 UNSUPPORTED — 3 is the MG's hardware-confirmed rejection code, #48).
    val resultCode = if (isWhoop5 && frame.size > 12) frame[12].toInt() and 0xFF else null
    val resultLabel = when (resultCode) {
        0 -> "FAILURE"; 1 -> "SUCCESS"; 2 -> "PENDING"; 3 -> "UNSUPPORTED"
        null -> null; else -> "result$resultCode"
    }
    val verdict = when {
        resultCode == 3 -> "opcode 98 REJECTED by firmware (UNSUPPORTED) — evidence for the decompile's 87"
        hasPayload -> "opcode 98 ACCEPTED — ${pay.size}-byte payload"
        else -> "opcode 98 answered with a bare stub — ambiguous"
    }

    val sb = StringBuilder()
    sb.append("#592 EXTENDED-BATTERY PROBE — ").append(fam).append('\n')
    sb.append("Verdict: ").append(verdict).append('\n')
    if (resultLabel != null) sb.append("Result code @12: ").append(resultLabel).append('(').append(resultCode).append(")\n")
    // Full raw hex on ONE line so it copies cleanly for sharing.
    sb.append("\nRaw frame (").append(frame.size).append(" B):\n")
    sb.append(frame.joinToString("") { "%02x".format(it) }).append('\n')

    var payloadHex: String? = null
    if (hasPayload) {
        payloadHex = pay.joinToString("") { "%02x".format(it) }
        sb.append("\nPayload (").append(pay.size).append(" B, CRC excluded):\n")
        sb.append(hexGrid(pay))
        // NOOP's decoder reads the pack voltage at payload bytes 7..8 (LE) — but that offset is only
        // confirmed on WHOOP 4.0 (the 5/MG response to 98 is an undecoded stub, #592), so DON'T print
        // a decoded voltage for 5/MG where it'd be a guess presented as fact; the raw grid stands.
        if (!isWhoop5 && pay.size >= 9) {
            val mv = (pay[7].toInt() and 0xFF) or ((pay[8].toInt() and 0xFF) shl 8)
            sb.append("\nVoltage: ").append("%.2f V".format(java.util.Locale.US, mv / 1000.0))
                .append("  (mV=").append(mv).append(" @07) — the field NOOP already reads\n")
        }
        // Per-byte diff vs the previous capture — the field-mapping signal.
        sb.append('\n')
        if (prevPayloadHex != null && prevPayloadHex.length == payloadHex.length) {
            val prev = prevPayloadHex.chunked(2).map { it.toInt(16) }
            val deltas = StringBuilder()
            for (i in pay.indices) {
                val a = prev[i]
                val b = pay[i].toInt() and 0xFF
                if (a != b) deltas.append(" @%02d:%02x→%02x".format(i, a, b))
            }
            if (deltas.isEmpty()) {
                sb.append("Δ vs previous capture: identical — re-probe at a different % / after wear to expose the fields")
            } else {
                sb.append("Δ vs previous capture:").append(deltas).append('\n')
                sb.append("(a byte tracking battery % = SoC/capacity; drifting with wear = temperature; only ever climbing = cycle count)")
            }
        } else {
            sb.append("Δ vs previous capture: first capture — probe again at another battery % to diff")
        }
    } else {
        sb.append("\nNo payload beyond the command byte (bare stub) — no data over the battery event; ")
        sb.append("opcode 98 may be an unknown-command ack on this firmware")
    }
    return sb.toString() to payloadHex
}

/** Offset-labelled hex grid, 8 bytes per row ("  @00  0d 01 …"), for the #592 payload dump. */
internal fun hexGrid(bytes: ByteArray): String {
    val sb = StringBuilder()
    var i = 0
    while (i < bytes.size) {
        sb.append("  @%02d ".format(i))
        var j = i
        while (j < minOf(i + 8, bytes.size)) {
            sb.append(" %02x".format(bytes[j]))
            j++
        }
        sb.append('\n')
        i += 8
    }
    return sb.toString()
}

/** #690: sentinel value of [bodyLocationProbe] between sending the probe and its reply landing. */
internal const val WAITING_BODY_LOCATION_PROBE = "__waiting__"

/** #690: how long to wait for a body-location COMMAND_RESPONSE before treating silence as "no reply". */
internal const val BODY_LOCATION_PROBE_TIMEOUT_MS = 8_000L

/** #690: persisted previous body-location payload hex, so a new capture can diff against it. */
internal const val KEY_690_PREV_PAYLOAD = "noop.690.prevPayload"

/** Sentinel value of [batteryPackProbe] between sending the cmd-151 probe and its reply landing. */
internal const val WAITING_BATTERY_PACK_PROBE = "__waiting__"

/** How long to wait for a cmd-151 COMMAND_RESPONSE before treating the silence as "no reply".
 *  Same window as the #690 probe — long enough to ride out a mid-flight sync, short enough that
 *  the dialog does not hang. */
internal const val BATTERY_PACK_PROBE_TIMEOUT_MS = 8_000L

/** #2338: how long the read-only advertising-name probe waits before calling silence a result. */
internal const val ADVERTISING_NAME_PROBE_TIMEOUT_MS = 8_000L

/** #2338: how long opcode 140 stays admitted after a confirmed rename write. Short on purpose:
 *  the frame is queued immediately, so this only has to cover the write queue's drain, and a
 *  window that outlived the send would widen what a default install can form. */
internal const val ADVERTISING_NAME_WRITE_WINDOW_MS = 3_000L
/** Snapshot key used by [MgConfigSnapshotStore] for advertising-name (`140`/`141`) baselines. */
internal const val ADVERTISING_NAME_SNAPSHOT_KEY = "advertising_name"

/** In-flight sentinel for the #2338 probe. The 5/MG allow-list admits opcode 141 ONLY while this
 *  is in place, so a default install can never form those bytes. */
internal const val WAITING_ADVERTISING_NAME_PROBE = "__waiting__"

/**
 * Blank the pack's six address bytes inside the raw frame dump, leaving every other byte
 * readable. [cmdOff] + 5 is the address offset the decoder uses; [decoded] gates the edit so a
 * frame that did NOT decode keeps all of its bytes, offsets being the open question there.
 */
internal fun maskPackAddrInDump(rawHex: String, cmdOff: Int, decoded: Boolean): String {
    if (!decoded) return rawHex
    val from = (cmdOff + 5) * 2
    val to = from + 12
    if (from < 0 || to > rawHex.length) return rawHex
    return rawHex.substring(0, from) + "••••••••••••" + rawHex.substring(to)
}

/**
 * Mask the pack's six address bytes inside the event-census `payload=` hex, and nothing else.
 * Event 109 (the pushed pack record, see BatteryPackInfo) carries the pack's BT address at
 * payload offset 5..10. `redactStrapLogPii` lifts an ASCII serial out of a hex run but has no
 * rule that reaches a colon-less address, so without this the census publishes the address in
 * every shared strap log. The present flag and a complete address are enough to redact;
 * a truncated serial or charge field does not make the address public.
 */
internal fun maskPackAddrInEventPayload(payloadHex: String, frame: ByteArray): String {
    val recordBase = BatteryPackInfo.EVENT_RECORD_BASE
    val end = recordBase + 1 + 6
    val limit = Framing.payloadLimit(frame, DeviceFamily.WHOOP5)
    if (BatteryPackInfo.WHOOP5_EVENT_PAYLOAD_START + end > limit || end * 2 > payloadHex.length) return payloadHex
    if ((frame[10].toInt() and 0xFF) != BatteryPackInfo.PACK_INFO_EVENT ||
        frame[BatteryPackInfo.WHOOP5_EVENT_PAYLOAD_START + recordBase] != 1.toByte()
    ) return payloadHex
    val from = (recordBase + 1) * 2
    val to = end * 2
    return payloadHex.substring(0, from) + "••••••••••••" + payloadHex.substring(to)
}

/**
 * First and last octet of a pack's BT address, the rest masked — the same shape
 * `redactStrapLogPii` gives a colon-formatted MAC, applied at the SOURCE because this report
 * also reaches a copy-to-clipboard dialog that the scrubber never sees.
 */
internal fun maskPackBtAddr(btAddr: String?): String {
    if (btAddr.isNullOrEmpty()) return "<none>"
    if (btAddr.length != 12) return "<malformed>"
    return "${btAddr.take(2)}:••:••:••:••:${btAddr.takeLast(2)}"
}

/**
 * Format a cmd-151 COMMAND_RESPONSE into a readable report for the Devices dialog + strap log.
 * Pure, so it is unit-testable without a strap. [cmdOff] is the response-command byte offset
 * (10 on 5/MG; a WHOOP 4.0 has no pack command at all and is not expected to answer).
 *
 * Reports BOTH readings of the SoC word deliberately. The tenths-of-a-percent interpretation is
 * an UNVALIDATED CANDIDATE re-derived from two captured frames, and the same raw value is
 * equally consistent with mAh remaining; the committed "absent" vector is all zeros, so the pair
 * confirms the present-flag discriminator and says nothing about the unit. Asserting one reading
 * here would be a diagnostic claiming more than it can attribute, so the raw word is shown beside
 * both and the operator settles it with a second capture at a different pack level.
 */
internal fun formatBatteryPackProbe(frame: ByteArray, cmdOff: Int): String {
    val sb = StringBuilder()
    val info = com.noop.protocol.BatteryPackInfo.decode(frame, cmdOff)
    sb.append("GET_BATTERY_PACK_INFO (151) response, ${frame.size} bytes, cmdOff=$cmdOff\n")
    // The dump is the evidence, so it stays whole EXCEPT the six address bytes, and only once
    // `decode` has confirmed the layout. `redactStrapLogPii` lifts the serial out of a hex run
    // but has no rule that can reach a colon-less address, so without this the pack's MAC ships
    // in both sinks even after scrubbing. Masked at a KNOWN offset only: when decode returned
    // null the offsets are precisely what is in question, and blanking a guessed range there
    // would destroy the evidence the operator opened this probe to read.
    val rawHex = frame.joinToString("") { "%02x".format(it) }
    sb.append("raw: ${maskPackAddrInDump(rawHex, cmdOff, info != null && info.present)}\n\n")
    if (info == null) {
        sb.append("DID NOT DECODE as a 151 SUCCESS response at this offset.\n")
        sb.append("Either the reply is not a 151 response, or its result byte is not SUCCESS, or\n")
        sb.append("the frame is shorter than the candidate layout needs. The raw hex above is the\n")
        sb.append("evidence — the opcode may be right and the OFFSETS wrong.")
        return sb.toString()
    }
    if (!info.present) {
        sb.append("present = FALSE — the strap reports NO pack attached.\n")
        sb.append("If a pack IS physically attached right now, the present-flag offset is wrong.")
        return sb.toString()
    }
    sb.append("present = TRUE\n")
    // logSafe + a masked address, NOT the raw pair. This report goes to the SHAREABLE strap log
    // AND to a dialog with a copy button, and neither identifier survives contact with the
    // scrubber: `redactStrapLogPii` keys the serial rule on a literal "WHOOP " prefix (a bare
    // `serial  = BB5AP…` matches nothing) and keys the MAC rule on COLONS, which `btAddr`'s
    // colon-less `joinToString("")` never produces. The pack-log line in
    // `handleCommandResponse` already learned this and says so; a probe that prints them raw
    // would walk both straight back out. Three characters tell two packs apart, and the first
    // and last octet tell two addresses apart, which is all a diagnostic needs.
    sb.append("serial  = ${com.noop.data.WhoopSerialIdentity.logSafe(info.serial)}\n")
    sb.append("bt addr = ${maskPackBtAddr(info.btAddr)}\n")
    // Read the SoC word straight from the frame rather than reconstructing it from the decoded
    // Double — decode() already bounds-checked this offset when it returned present=true, and a
    // float round-trip could land the raw value one off.
    val rawWord = (frame[cmdOff + 27].toInt() and 0xFF) or ((frame[cmdOff + 28].toInt() and 0xFF) shl 8)
    sb.append("SoC raw word = $rawWord\n")
    sb.append("  read as tenths-of-a-percent: ${rawWord / 10.0}%\n")
    sb.append("  read as-is (e.g. mAh):       $rawWord\n")
    if (rawWord > 1000) {
        sb.append("  NOTE raw > 1000, so it CANNOT be tenths of a percent — this is not SoC%.\n")
    }
    sb.append("\nCompare against the pack's actual level, then capture again at a clearly\n")
    sb.append("different level: a reading that tracks the gauge and stays <= 1000 is SoC%.")
    return sb.toString()
}

/** #761: sentinel value of [featureFlagProbe] while the read-only enumeration walk is running. */
internal const val WAITING_FEATURE_FLAG_PROBE = "__waiting__"

/** #761: per-step reply window. Each 118 is only sent after the previous reply lands, so this
 *  bounds one round-trip, not the whole walk. */
internal const val FEATURE_FLAG_PROBE_TIMEOUT_MS = 8_000L

/** #103: sentinel value of [deviceConfigProbe] while the read-only VALUE probe is walking. */
internal const val WAITING_DEVICE_CONFIG_PROBE = "__waiting__"

/** #103: per-step reply window. Each read is only sent after the previous reply lands (or times
 *  out), so this bounds one round-trip, not the whole plan. */
internal const val DEVICE_CONFIG_PROBE_TIMEOUT_MS = 8_000L

/**
 * #690: format a GET_BODY_LOCATION_AND_STATUS (0x54) COMMAND_RESPONSE into a clean, readable,
 * copyable report — verdict, full raw hex, an offset-labelled payload grid, the four decoded fields
 * (revision / location + enum label / confidence / status), and a per-byte diff vs [prevPayloadHex].
 * READ-ONLY: never changes wear detection, sleep gating, or scoring. Pure + deterministic so it's
 * unit-tested without a strap. Byte-identical to the Swift [BodyLocationProbe.format]. [cmdOff] is the
 * response-command byte offset (6 on WHOOP4, 10 on 5/MG); the 4-byte CRC32 trailer is excluded.
 *
 * Protocol facts (0x54, the 4-byte layout, the location enum) are RE'd from the WHOOP app and
 * reimplemented here in NOOP's own code — facts, not copied expression (see ATTRIBUTION.md).
 */
internal fun formatBodyLocationProbe(
    frame: ByteArray,
    cmdOff: Int,
    isWhoop5: Boolean,
    prevPayloadHex: String?,
): Pair<String, String?> {
    val fam = if (isWhoop5) "WHOOP 5/MG" else "WHOOP 4.0"
    val payStart = cmdOff + 1
    val payEnd = frame.size - 4
    val hasPayload = payEnd > payStart
    val pay = if (hasPayload) frame.copyOfRange(payStart, payEnd) else ByteArray(0)

    val resultCode = if (isWhoop5 && frame.size > 12) frame[12].toInt() and 0xFF else null
    val resultLabel = when (resultCode) {
        0 -> "FAILURE"; 1 -> "SUCCESS"; 2 -> "PENDING"; 3 -> "UNSUPPORTED"
        null -> null; else -> "result$resultCode"
    }
    val verdict = when {
        resultCode == 3 -> "opcode 84 REJECTED by firmware (UNSUPPORTED)"
        hasPayload -> "opcode 84 ACCEPTED — ${pay.size}-byte payload"
        else -> "opcode 84 answered with a bare stub — ambiguous"
    }

    val sb = StringBuilder()
    sb.append("#690 BODY-LOCATION PROBE — ").append(fam).append('\n')
    sb.append("Verdict: ").append(verdict).append('\n')
    if (resultLabel != null) sb.append("Result code @12: ").append(resultLabel).append('(').append(resultCode).append(")\n")
    sb.append("\nRaw frame (").append(frame.size).append(" B):\n")
    sb.append(frame.joinToString("") { "%02x".format(it) }).append('\n')

    var payloadHex: String? = null
    if (hasPayload) {
        payloadHex = pay.joinToString("") { "%02x".format(it) }
        sb.append("\nPayload (").append(pay.size).append(" B, CRC excluded):\n")
        sb.append(hexGrid(pay))
        // 4-byte revision/location/confidence/status record — decoded only on WHOOP4, where the
        // inner payload starts at cmdOff+1. On 5/MG the puffin envelope inserts a result code @12
        // (= pay[1]), so decoding here would mislabel the RESULT CODE as the location; until a real
        // 5/MG capture maps the offset, 5/MG shows the raw grid only. Twin of Swift BodyLocationProbe.
        if (!isWhoop5 && pay.size >= 4) {
            val revision = pay[0].toInt() and 0xFF
            val location = pay[1].toInt() and 0xFF
            val confidence = pay[2].toInt() and 0xFF
            val status = pay[3].toInt() and 0xFF
            sb.append("\nDecoded:\n")
            sb.append("  revision:   ").append(revision).append('\n')
            sb.append("  location:   ").append(location).append("  (").append(bodyLocationLabel(location)).append(")\n")
            sb.append("  confidence: ").append(confidence).append("  (raw)\n")
            sb.append("  status:     ").append(status).append("  (raw)\n")
        } else if (!isWhoop5) {
            sb.append("\nPayload shorter than the 4-byte body-location record — fields kept raw only\n")
        } else {
            sb.append("\n5/MG: the record's offset inside the puffin envelope is unconfirmed — NOT decoded (the raw grid above stands); a real capture is needed to map the fields\n")
        }
        sb.append('\n')
        if (prevPayloadHex != null && prevPayloadHex.length == payloadHex.length) {
            val prev = prevPayloadHex.chunked(2).map { it.toInt(16) }
            val deltas = StringBuilder()
            for (i in pay.indices) {
                val a = prev[i]
                val b = pay[i].toInt() and 0xFF
                if (a != b) deltas.append(" @%02d:%02x→%02x".format(i, a, b))
            }
            if (deltas.isEmpty()) {
                sb.append("Δ vs previous capture: identical — re-probe after moving/re-seating the strap to expose the fields")
            } else {
                sb.append("Δ vs previous capture:").append(deltas)
            }
        } else {
            sb.append("Δ vs previous capture: first capture — probe again in another position to diff")
        }
    } else {
        sb.append("\nNo payload beyond the command byte (bare stub) — this reply carried no body-location data, which is not the same as the firmware having none (see the Verdict above)")
    }
    return sb.toString() to payloadHex
}

/** #690: 0x54 location enum. Unknown/gap values (e.g. 6) fall through to a raw label so a reading is
 *  preserved, never crashes, and is never coerced to a known position. Twin of Swift's locationLabel. */
internal fun bodyLocationLabel(v: Int): String = when (v) {
    0 -> "UNKNOWN"; 1 -> "WRIST"; 2 -> "BICEP"; 3 -> "CALF"; 4 -> "SIDE_TORSO"
    5 -> "GLUTE"; 7 -> "ANKLE"; 128 -> "NOT_CONCLUSIVE"; 160 -> "UNKNOWN_GARMENT"
    else -> "raw$v"
}

internal const val MAX_AUTO_CONTINUES = 24

/** #364 "more backlog remains" margin (seconds): how far ahead the strap must be of our persisted
 *  data frontier before we treat it as behind, not clock noise. Matches the Swift
 *  BackfillContinuation.defaultBehindGapSeconds (and StuckStrapDetector's behindGapSeconds). */
internal const val AUTO_CONTINUE_BEHIND_GAP_SECONDS = 300L

/** #1151: rolling window over which detailed-capture frame timing is summarised into one line. */
internal const val FRAME_TIMING_SUMMARY_WINDOW_MS = 60_000L

/** One detailed-capture line summarising [counts] (frame typeName → count) over [windowSec] seconds,
 *  types listed most-frequent first: `frameTiming 60s: 84 frame(s) [EVENT×40, COMMAND_RESPONSE×30,
 *  METADATA×14]`. Empty counts → a `0 frame(s) []` line (harmless; the caller only flushes after real
 *  frames). Pure/deterministic (ties broken by type name) so it's unit-testable. */
internal fun formatFrameTimingSummary(counts: Map<String, Int>, windowSec: Long): String {
    val total = counts.values.sum()
    val types = counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .joinToString(", ") { "${it.key}×${it.value}" }
    return "frameTiming ${windowSec}s: $total frame(s) [$types]"
}

/** #928: how far past the WALL CLOCK the strap-reported "newest" may sit before it is implausible.
 *  A strap clock set in the FUTURE makes [dataRangeNewestUnix] read ahead of every real frontier,
 *  so the "backlog remains" guard would report backlog forever and burn the whole auto-continue
 *  cap in EMPTY offloads on every connect. 48 h absorbs genuine timezone confusion and mild drift;
 *  nothing legitimate banks records two days ahead of the phone's clock. Mirrors the Swift
 *  BackfillContinuation.defaultFutureSkewSeconds. */
internal const val AUTO_CONTINUE_FUTURE_SKEW_SECONDS = 48L * 3600L

/**
 * #1012: is the strap-reported "newest banked record" FUTURE-dated beyond the skew allowance —
 * more than [futureSkewSeconds] past the wall clock? The strap's clock was then ahead when it wrote
 * that record (#928), so its range answer AND its freshly-persisted rows are untrustworthy
 * as backlog evidence. It says nothing about what the clock shows now. Pure, and shared between [shouldAutoContinue] (it gates 2a AND 2b) and the
 * call site's honest stop log so the two can never disagree on the reason. null ⇒ false: an
 * unanswered range is UNKNOWN, not future-dated, and 2b's stale-epoch rescue (#451) still applies
 * to it. Mirrors the Swift `BackfillContinuation.isFutureDatedNewest`.
 */
internal fun isFutureDatedNewest(
    strapNewestTs: Long?,
    wallNowUnix: Long,
    futureSkewSeconds: Long = AUTO_CONTINUE_FUTURE_SKEW_SECONDS,
): Boolean = strapNewestTs != null && strapNewestTs > wallNowUnix + futureSkewSeconds

/**
 * What the page says when the strap's newest record is dated ahead of the phone ([isFutureDatedNewest]); null otherwise.
 * It speaks of the records and not of the strap's clock. The clock can be right again while the old records still lead, and
 * only the strap's own answer says what it shows (`StrapClock.kt`, which also asks the user before it is set).
 */
internal fun futureDatedRecordsBanner(strapNewestTs: Long?, wallNowUnix: Long): String? =
    if (!isFutureDatedNewest(strapNewestTs, wallNowUnix)) null
    else "The strap holds records dated ahead of today. Goose cannot tell when they were measured, so it leaves them out of " +
        "your days. Records with the right date still arrive."

/**
 * Decides whether a backfill session that ended on the 60s IDLE cap (NOT a true HISTORY_COMPLETE)
 * should immediately re-kick another offload instead of tearing down to wait the 900s periodic
 * floor (#364). The strap offloads OLDEST-first at ~60s/session with no auto-continue, so on a
 * deep backlog each connection drains only the oldest pass then waits — "last night" can take many
 * connections even while the strap stays connected. Auto-continuing drains it in back-to-back
 * passes. Pure predicate so it's unit-testable without a live GATT stack; mirrors Swift
 * `BackfillContinuation.shouldAutoContinue` byte-for-behaviour.
 *
 * ALL four guards must hold:
 *  1. [stillConnected] — connected + bonded; a dropped link uses the normal reconnect path.
 *  2. backlog remains — the strap's newest banked record ([strapNewestTs], GET_DATA_RANGE) is
 *     AHEAD of our persisted data frontier ([ourFrontierTs] = max persisted HR ts) by more than
 *     [behindGapSeconds]. Comparing the frontier (not the trim u32, which climbs on empty ENDs even
 *     when stuck) separates "more to fetch" from "caught up / off-wrist". null on either side ⇒
 *     unknown ⇒ don't auto-continue.
 *  3. [lastTrimAdvanced] — the just-ended session actually moved the strap's trim cursor. A frozen
 *     cursor (console-only / refusing to trim) would spin forever; stop and let the floor retry.
 *  4. [consecutiveCount] < [maxAutoContinues] — hard per-connection cap.
 *
 * #1012: a FUTURE-dated [strapNewestTs] (more than [futureSkewSeconds] past the wall clock, #928)
 * not only nulls guard 2a — it also STOPS guard 2b. A future-clock strap banks future-dated
 * records, so the rows it hands over are future-timestamped too and "real rows persisted" is no
 * evidence of genuine backlog; 2b would chase the future-dated range through the whole cap (every
 * consecutive pass back-to-back, each to its idle timeout — the reported ~15-min sync). The stale/PAST-epoch
 * case 2b actually exists for (#451) reads BEHIND the frontier, never future-dated, so it is
 * untouched.
 */
internal fun shouldAutoContinue(
    stillConnected: Boolean,
    strapNewestTs: Long?,
    ourFrontierTs: Long?,
    wallNowUnix: Long,
    lastTrimAdvanced: Boolean,
    consecutiveCount: Int,
    persistedSensorRows: Boolean = false,
    maxAutoContinues: Int = MAX_AUTO_CONTINUES,
    behindGapSeconds: Long = AUTO_CONTINUE_BEHIND_GAP_SECONDS,
    futureSkewSeconds: Long = AUTO_CONTINUE_FUTURE_SKEW_SECONDS,
    historyComplete: Boolean = false,
): Boolean {
    if (!stillConnected) return false                          // 1
    if (consecutiveCount >= maxAutoContinues) return false      // 4 (cap)
    if (!lastTrimAdvanced) return false                        // 3 (don't spin on a frozen cursor)
    // 3b (#1144/#1146): a session that persisted NO NEW sensor rows never auto-continues, whatever the
    // reported frontier gap. When the strap advertises a `newest` AHEAD of our frontier but the offload
    // for that range banks no new rows (a PHANTOM gap — a timestamp it won't actually offload, a
    // console-only tail, or a dup re-offload of already-synced data), 2a below would latch `true`
    // forever: the frontier can't advance without new rows, so `newest - frontier` stays > gap and it
    // re-fires to the full cap in empty offloads (the storm re-observed on a real 4.0 in the 260810
    // capture — 145 re-kicks/hr). `lastTrimAdvanced` (3) doesn't catch it — the trim u32 climbs on
    // empty ENDs. `persistedSensorRows` is `sessionRowsPersisted > 0` (the frontier ADVANCED this pass)
    // captured ONCE in `exitBackfilling` — NOT a fresh read of `sync.totals` at the
    // decision site (that live counter, mutated by trailing frames / a re-kicked session across the
    // main-looper↔BLE-thread boundary, disagreed with the empty verdict and spun to the cap), and NOT
    // `decodedChunks`/`bankedSensorRecords` (a dup-only or reject-frame re-offload DECODES frames but
    // banks 0 NEW rows — it must also stop, not spin on already-synced data). Stop and let the 15-min
    // floor retry; a real backlog pass persists new rows so this only bites the empty/dup spin.
    if (!persistedSensorRows) return false
    // #928: a strap clock set in the FUTURE makes "newest" read ahead of ANY real frontier, so 2a
    // would report backlog forever and drive up to the full cap in EMPTY offloads on every
    // connect. A newest more than [futureSkewSeconds] past [wallNowUnix] (the REAL wall clock,
    // passed in so the predicate stays pure) is implausible: exclude it from 2a.
    val futureDated = isFutureDatedNewest(strapNewestTs, wallNowUnix, futureSkewSeconds)
    val newest = strapNewestTs?.takeIf { !futureDated }
    val frontier = ourFrontierTs
    // 2a: strap reports newer data than we hold — reliable WHEN its clock epoch is sane.
    if (newest != null && frontier != null && (newest - frontier) > behindGapSeconds) return true
    // #1012: a future-dated newest also gates 2b, not just 2a. A strap whose clock is set ahead
    // (#928) BANKED future-dated records, so the rows this session persisted are themselves
    // future-timestamped — "real rows" is NOT evidence of genuine backlog there, and 2b used to
    // chase the future-dated range through the whole cap (every consecutive pass back-to-back,
    // each run to its idle timeout: the reported ~15-min sync). Stop after this single pass; the periodic
    // floor keeps draining across connects, restoring the pre-#928 single-pass behaviour. The
    // stale/PAST-epoch case 2b exists for (#451) reads BEHIND the frontier, never future-dated,
    // so it falls through untouched below.
    if (futureDated) return false
    // T1-1: after a clean HISTORY_COMPLETE the strap explicitly signaled it finished draining.
    // Only auto-continue if guard 2a above positively proved more backlog remains (> behindGapSeconds);
    // never fall through to unconditional persistedSensorRows (which fired a guaranteed empty
    // AUTO_CONTINUE tail after every productive HISTORY_COMPLETE). Keep guard 2b on idle timeouts
    // (`historyComplete == false`) so multi-chunk timeout backlogs still drain under stale/null ranges.
    if (historyComplete) return false
    // 2b (#451): GET_DATA_RANGE's "newest" can read a STALE / wrong-epoch value — a strap that was
    // fully discharged (or carries a previous owner's history) banks records across multiple clock
    // epochs and can latch an OLD one (e.g. 2024 when the real newest is 2026). That false "already
    // past it" would stop the drain after ONE session and make the user tap the strap to re-trigger
    // (#364 / #451). But guard #3 proved the trim advanced, so if this session also PERSISTED NEW
    // SENSOR ROWS the strap is still handing over real backlog — keep going. Empty / console-only / dup
    // ENDs persist no new rows, so a stuck or caught-up strap won't spin; the cap bounds it regardless.
    return persistedSensorRows
}

// #927: Continuous HRV "overnight only" window (pure, unit-tested in ContinuousHrvWindowTest).
//
// The window reuses the app's quiet-hours convention byte-for-byte (NotifPrefs.inQuietHours /
// SedentaryDetector.windowContains): minutes since LOCAL midnight, inclusive start, exclusive
// end, and the window may wrap midnight (22:00 → 07:00 by default). Local wall time keeps it
// DST-agnostic the same way quiet hours are: a DST jump moves the wall clock, the window
// definition never changes.

/** Wrap-aware membership: is [minuteOfDay] inside `[startMin, endMin)`, where the window may
 *  cross midnight? Byte-for-byte the quiet-hours semantics. Mirrors the Swift
 *  `ContinuousHrvSchedule.windowContains`. */
internal fun overnightWindowContains(minuteOfDay: Int, startMin: Int, endMin: Int): Boolean =
    if (startMin <= endMin) minuteOfDay >= startMin && minuteOfDay < endMin
    else minuteOfDay >= startMin || minuteOfDay < endMin

/** The composed continuous-capture mode (#927): false when the feature is off; true 24/7 when
 *  [overnightOnly] is off (ALWAYS, the pre-#927 behaviour, so existing users read it with no
 *  migration since the new key defaults to false); window-gated when both are on. Mirrors the
 *  Swift `ContinuousHrvSchedule.streamWanted`. */
internal fun continuousHrvStreamWanted(
    continuousHrv: Boolean,
    overnightOnly: Boolean,
    minuteOfDay: Int,
    startMin: Int,
    endMin: Int,
): Boolean {
    if (!continuousHrv) return false
    if (!overnightOnly) return true
    return overnightWindowContains(minuteOfDay, startMin, endMin)
}
