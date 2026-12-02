package com.noop.ble


/**
 * Immutable snapshot of the live connection + biometric state.
 *
 * Direct port of Strand's `LiveState` (Strand/BLE/LiveState.swift), reduced to the fields the
 * Android UI consumes. Where the Swift app used an `@Published` ObservableObject with closures
 * (`onDoubleTap`, `onWristChange`), the Android port surfaces the most-recent physical input through
 * [lastEvent] and exposes wrist-wear through [worn]; the ViewModel reacts to changes in this flow.
 *
 *  - [connected]   GATT connection is up (CBPeripheral didConnect)
 *  - [bonded]      one confirmed write to the command char has been ACKed (the WHOOP "bond")
 *  - [heartRate]   most-recent plausible BPM (30..220) from the standard 0x2A37 profile OR the
 *                  custom REALTIME_DATA frame
 *  - [rr]          most-recent R-R intervals (ms); the standard profile is the reliable source
 *  - [batteryPct]  battery percent — 5/MG: 0x2A19 whole %; WHOOP 4: GET_BATTERY_LEVEL response u16/10
 *                  (the 4.0's 0x2A19 is a stub constant 100 and is ignored, #77)
 *  - [worn]        wrist-wear from WRIST_ON/WRIST_OFF events; defaults true (Swift parity) so
 *                  wear-gated features work before the first event lands
 *  - [lastEvent]   the most-recent strap EVENT string ("WRIST_ON(9)", "DOUBLE_TAP(14)", …)
 */
data class LiveState(
    val connected: Boolean = false,
    val bonded: Boolean = false,
    /** True ONLY when the link reached a GENUINE encrypted bond — the 5/MG CLIENT_HELLO ack, the WHOOP4
     *  confirmed-write bond, or a strap-reported BLE_BONDED event. NOT set by standard-profile HR flowing on a
     *  5/MG (#69), which sets [hrLinked] only, nor by an unencrypted-offload probe success (also [hrLinked]) —
     *  so [linkEstablished] can be true while this is false ("Live HR, not fully paired"). WHOOP 4 always
     *  reaches a genuine bond, so the two track together there. Port of macOS LiveState.encryptedBond. */
    val encryptedBond: Boolean = false,
    val historyCaptureBlocked: Boolean = false,
    val subscriptionsReady: Boolean = false,
    val writeStalled: Boolean = false,
    /** True ONLY when a non-WHOOP live source (currently the Oura ring) is actively streaming live HR.
     *  This is the green "streaming" signal for sources with no WHOOP-style encrypted bond: it is
     *  DELIBERATELY separate from [bonded], which carries WHOOP encrypted-bond + buzz semantics (it gates
     *  haptics) and must NOT be set by the Oura path. The owning source sets it true in its streaming
     *  branch and false at every teardown. Twin of macOS LiveState.streamingLiveHR (#903). */
    val streamingLiveHR: Boolean = false,
    /** Label of the [LinkStateMachine] state ("down(idle)", "connected-unbonded", "bonded-encrypted", ...). */
    val linkState: String = "down(idle)",
    /** 5/MG only: standard-profile HR has flowed on this link. Data flow, not a bond: [bonded] stays with the OS
     *  bond state and the encrypted result. Read through [linkEstablished]; cleared at every teardown. */
    val hrLinked: Boolean = false,
    val heartRate: Int? = null,
    val rr: List<Int> = emptyList(),
    /** Monotonic count of R-R packet arrivals, bumped by every [withRRIntervals] call. Consume
     *  packets via `Flow<LiveState>.rrPackets()` (keyed on this), never by watching [rr] — see
     *  LiveRrPackets.kt. Twin of macOS LiveState.rrSeq. */
    val rrSeq: Long = 0,
    /** Rolling UI buffer of recent R-R intervals (capped, oldest dropped first). The standard BLE HR
     *  notification usually carries only one or two intervals per packet, so the Live console needs a
     *  short history to render a moving R-R strip / rolling RMSSD. Appended (never replaced) via
     *  [withRRIntervals]; emptied by [clearedBiometrics]. Twin of macOS LiveState.rrRecent (PR#191). */
    val rrRecent: List<Int> = emptyList(),
    val batteryPct: Double? = null,
    /** Strap battery pack VOLTAGE (mV), decoded from the ~8-min BATTERY_LEVEL event (mv@21/@25) and the
     *  GET_EXTENDED_BATTERY_INFO response (#592). Shown on the Devices card as a "x.xx V" readout beside
     *  the percent. null until the first battery event lands. */
    val batteryMv: Int? = null,
    /** Strap firmware version captured during the connect handshake: WHOOP 4.0 reports `fw_harvard`
     *  (a.b.c.d) via REPORT_VERSION_INFO, WHOOP 5/MG reports `fw_version` via GET_HELLO. Shown on the
     *  Devices card. Null until the handshake response decodes. The Swift WhoopProtocol decodes the
     *  same fields; this is the Android send → state → UI wiring. */
    val strapFirmware: String? = null,
    /** Historical record layout version (`hist_version`, e.g. v24/v25 on WHOOP 4.0) observed from the
     *  active connection's backfill. This is distinct from [strapFirmware]: FW 41.17.6.0 is the strap
     *  firmware build, while v24/v25 is the binary layout used by banked history records. */
    val historyLayoutVersion: Int? = null,
    /** Charging flag. Two sources, and they mean different things (#1935).
     *
     *  The authority is BATTERY_LEVEL — wire observation: u8 bit0 (4.0 @26 / 5/MG @29, ~every 8 min on
     *  captured links). That is a LEVEL signal from the strap's own gauge: every live battery event
     *  rewrites this flag, whatever it was.
     *
     *  On a 5/MG it is ALSO set by BATTERY_PACK_CONNECTED(21) and cleared by BATTERY_PACK_REMOVED(22),
     *  which is a latency win — 21 leads CHARGING_ON(7) by up to ~17 s in captures, so the pill responds
     *  when the pack goes on. But 21 means A PACK WAS ATTACHED, not that charging began. They diverge on
     *  a depleted pack or a poor contact: 21 fires, 7 never does, and this reads true while nothing
     *  charges.
     *
     *  THAT STATE IS BOUNDED, which is why it is documented rather than split. It does not last until 22:
     *  the next live BATTERY_LEVEL overwrites it from the strap's own GAUGE, so the window is about one
     *  battery cadence, and the gauge always gets the last word.
     *
     *  THE GAUGE ONLY GETS THE LAST WORD BECAUSE NOTHING ELSE REPEATS. That is a real constraint, not an
     *  observation (#1935): the pushed pack-info event (109) used to write charging=true too, keyed on
     *  pack PRESENCE plus a plausible SoC, as an anti-staleness half for a missed attach edge. It repeats
     *  every couple of minutes, so it outran the ~8 min BATTERY_LEVEL and a flat or badly seated pack read
     *  "charging" for its whole attachment instead of self-correcting. It now writes [packSocPct] alone,
     *  which is what the anti-staleness job actually wanted. So: an EDGE may set this flag (7, 21, 22), a
     *  repeating presence signal must not, or the gauge stops being able to correct it.
     *
     *  It matters beyond the pill. [WhoopBleClient.idleThrottleActive] reads this flag and gates THREE
     *  levers, not one: the low-battery offload cadence, the GATT connection-priority throttle, and the
     *  continuous-capture pause behind the user's own "Pause HRV capture" percentage. So a strap on a flat
     *  pack can skip low-battery throttling and keep background capture running after the user asked for
     *  it to stop, for that window. [WhoopBleClient.batteryPollDue] also reads it, polling every tick
     *  instead of every other, which is harmless and arguably wanted with a pack on.
     *
     *  Flag only; battery % keeps its family source (#77). Cleared on disconnect so a stale flag can't
     *  outlive the link. Twin of macOS LiveState.charging. */
    val charging: Boolean? = null,
    /** Battery-pack charge, tenths-of-a-percent precision, from the pushed pack event (109) payload.
     *  5/MG only — a WHOOP 4.0 has no pack fuel gauge (its pack reads as a VOLTAGE via opcode 98, a
     *  different quantity). Null until the first pack event lands, cleared on BATTERY_PACK_REMOVED and
     *  on disconnect, so a removed pack or a dropped link can never leave a stale charge on the card.
     *
     *  There is deliberately no separate "pack attached" flag: nothing needs one. Non-null here already
     *  means a pack is attached and reporting, because the strap only sends the event while one is on. */
    val packSocPct: Double? = null,
    /** Wrist-wear from WRIST_ON/WRIST_OFF events. Defaults TRUE to match the macOS LiveState (Swift
     *  parity) — assume worn until the strap says otherwise. (Was false, which made the UI show
     *  "Worn: Off" forever when no WRIST_ON event arrived — issue #18.) */
    val worn: Boolean = true,
    /** The last wrist event on the CURRENT link (true = on, false = off), null until one arrives on it. Unlike [worn],
     *  which survives a disconnect, only this may say "Off the wrist" (iOS `LiveState.wristEventThisLink`). */
    val wristThisLink: Boolean? = null,
    val lastEvent: String? = null,
    /** The strap's current BLE advertising name (the WHOOP 4.0 device name from the OS), captured on
     *  connect. Drives the "Rename strap" card in Settings → Strap. Null until connected. */
    val advertisingName: String? = null,
    /** Status of the last strap-rename attempt (sent / validation reason), surfaced in Settings → Strap.
     *  Replaced by the next attempt. Twin of macOS LiveState.renameStatus. */
    val renameStatus: String? = null,
    /** True while actively scanning for the strap (so the UI can show "Searching…"). */
    val scanning: Boolean = false,
    /** Human-readable reason for the current state (why it can't connect, what to try). */
    val statusNote: String? = null,
    /** A WHOOP 5/MG strap was found. It connects and its battery reads, but live data needs an
     *  MG secure handshake that isn't supported yet — so the UI explains that honestly instead of
     *  showing the generic "charge it and put it on" checklist. */
    val whoop5Detected: Boolean = false,
    /** True while a historical offload session is running, so screens can say "Syncing strap
     *  history…" instead of presenting half-loaded data as final (#77). */
    val backfilling: Boolean = false,
    /** #1164 — true when the strap reports banked records newer than our local HR frontier (the strap
     *  has data we haven't ingested yet), even when no offload is actively running. Set from the
     *  GET_DATA_RANGE newest vs. the collector's latest HR sample, with the same 5-min
     *  `behindGapSeconds` the auto-continue predicate uses. Cleared on disconnect so a stale "pending"
     *  can't outlive the link. Drives the Today Rest "Pending sync" state so a provisional score isn't
     *  shown as final before the full night is offloaded. Twin of the Swift LiveState.historyPendingSync. */
    val historyPendingSync: Boolean = false,
    /** True while a post-history scoring pass is turning the newly stored raw streams into sleep and
     * daily metrics. Kept separate from [backfilling] so Sleep can distinguish downloading from calculating. */
    val analyzingHistory: Boolean = false,
    /** Chunks acked during the current offload session — an honest progress signal (total pending is
     *  unknowable from the protocol, so no percent). Republished every ~10 chunks: the foreground
     *  service re-posts its notification on EVERY LiveState emission, so per-chunk would spam it. */
    val syncChunksThisSession: Int = 0,
    /** Chunks decoded during the current offload session (populated in both peek and ACK modes). */
    val decodedChunksThisSession: Int = 0,
    /** Wall-clock (unix seconds) of the last ACK-on offload that ran to HISTORY_COMPLETE, or null.
     *  Never stamped during peek-only sessions (ACK 23 off). */
    val lastSyncAt: Long? = null,
    /** Wall-clock (unix seconds) of the last peek-mode offload session (ACK 23 off), or null. */
    val lastPeekAt: Long? = null,
    val peekingHistory: Boolean = false,
    /** Set when an offload ended abnormally (strap went quiet mid-sync / idle-watchdog fired), so a
     *  stalled history download isn't silent. Cleared on the next successful HISTORY_COMPLETE. (PR #85) */
    val lastSyncError: String? = null,
    /** True once this strap can actually hand over history — the UI mirror of the client's
     *  `connectHandshakeDone`, which [beginBackfill] already requires before it will request an offload.
     *
     *  Exposed because [linkEstablished] is NOT that condition and reads true too early: live HR sets it
     *  for a 5/MG that has never completed a handshake, so Today offered a pull-to-sync that was accepted
     *  by the gesture and then refused deeper down, silently. Gating on this makes the control unavailable
     *  exactly when the sync would have been declined anyway — never when it would have run. */
    val historyReady: Boolean = false,
    /** Set when a connect attempt fails because the strap wiped its Bluetooth bond — a firmware reset,
     *  or the official WHOOP app re-bonding it. The OS still holds a now-stale bond, so retrying the
     *  direct connect just re-fails. Carries an actionable forget+re-pair guide; cleared on the next
     *  successful connect. Parity with macOS LiveState.reconnectGuide (5/MG firmware reset, 2026-06). */
    val reconnectGuide: String? = null,
    /** Set when a WHOOP 5/MG strap keeps REFUSING the encrypted bond on connect (the strap is still
     *  bonded to the official WHOOP app, so a fresh just-works bond can't start). Carries concrete
     *  pairing-mode guidance; published once the refusal streak reaches two and cleared on a genuine
     *  bond or a fresh user-initiated connect. Parity with macOS LiveState.pairingHint (#78). The same
     *  text is mirrored into [statusNote] so the existing Live status surface shows it with no UI change. */
    val pairingHint: String? = null,
    /** EXPERIMENTAL R22 telemetry (#174): how many of the 15 enable_r22 SET_CONFIG flags the strap has
     *  ACKed since the last "Send enable sequence" tap. 15 = the strap accepted the whole sequence (it
     *  returns a COMMAND_RESPONSE per flag — hardware-confirmed). Reset per attempt + per session.
     *  Twin of macOS LiveState.r22FlagsAccepted. */
    val r22FlagsAccepted: Int = 0,
    /** Count of type-0x2F records seen this session OUTSIDE our own history offload. #494 showed these are
     *  historical-offload data (e.g. another BLE client pulling the strap's backlog over the shared notify
     *  channel), NOT a separate live R22 stream — type-0x2F is only ever the historical offload. Kept as a
     *  diagnostic counter, not a "deep stream unlocked" signal. Twin of macOS LiveState.deepPacketsThisSession. (#174) */
    val deepPacketsThisSession: Int = 0,
    /** #580: TRUE when a connected WHOOP 5/MG is streaming live HR fine but its firmware hands over NO
     *  history offload (it acks SEND_HISTORICAL_DATA but emits zero type-0x2F frames). The home/Settings
     *  surface then reads "connected, history sync experimental on 5.0" instead of a sync error, and the
     *  120s liveness bounce backs off so a healthy link isn't disconnected/rescanned every ~2 min. Set
     *  once empty offloads are SUSTAINED; cleared on connect or once the strap banks real records. Twin of
     *  macOS LiveState.historySyncExperimental. */
    val historySyncExperimental: Boolean = false,
    /** #689/#815: the strap's ring-buffer page backlog, sampled ONCE from the connect-time
     *  GET_DATA_RANGE reply and never re-polled mid-offload — the link is already firmware-paced, and
     *  #377 rules out re-polling for a readout. So this is a figure AT CONNECT, not a live one, and the
     *  Today sync chip's copy says so rather than letting a static number read as a stalled live one.
     *  A bounded ring measure (write pointer − read pointer against the ring size), never a percentage:
     *  the strap never reveals a total record count. Confirmed against real captures on WHOOP 4.0 and
     *  5.0/MG. null before the first reply this session, or when the frame did not decode. Twin of
     *  macOS LiveState.pagesBehindAtConnect. */
    val pagesBehindAtConnect: Int? = null,
    /** W3.2: structured (or labelled heuristic) `GET_DATA_RANGE` backlog readout sampled on this link.
     *  Cleared on disconnect alongside [pagesBehindAtConnect]. */
    val backlogAtConnect: com.noop.protocol.DataRangeReply.BacklogReadout? = null,
    /** #612: TRUE when the WHOOP-4/generic empty-offload streak ([emptySyncTracker]) is currently
     *  SUSTAINED (3+ consecutive completed-but-empty offloads). Not 5/MG-specific and not coupled to HR:
     *  a connected strap that keeps handing over nothing has this true regardless of live-HR status.
     *  Cleared on disconnect; re-derived from the next offload. Twin of macOS LiveState.sustainedEmptyOffload. */
    val sustainedEmptyOffload: Boolean = false,
) {
    internal enum class CaptureReconnect { HIDDEN, AVAILABLE, PENDING }

    internal fun captureReconnectAction(reserved: Boolean, backgroundRetry: Boolean): CaptureReconnect = when {
        reserved && backgroundRetry -> CaptureReconnect.AVAILABLE
        !connected || !historyCaptureBlocked -> CaptureReconnect.HIDDEN
        reserved -> CaptureReconnect.PENDING
        else -> CaptureReconnect.AVAILABLE
    }

    val peekIsLatest: Boolean get() {
        val peek = lastPeekAt ?: return false
        return peek > 0L && peek >= (lastSyncAt ?: 0L)
    }
    val syncAtForStatus: Long? get() = lastSyncAt.takeUnless { peekIsLatest }

    /** The link is up for consumers that need no bond: sync eligibility, keep-alive, last-device save, the
     *  connected display (the strap-alarm reconcile waits for [bonded]). True when bonded or when 5/MG HR is flowing. Send gates keep reading [bonded]. */
    val linkEstablished: Boolean get() = bonded || hrLinked

    /** Set the fresh-packet [rr] AND append the valid intervals onto the bounded [rrRecent] rolling
     *  buffer (oldest fall off first). Non-positive sentinels are dropped from the rolling buffer.
     *  Twin of macOS LiveState.setRRIntervals (PR#191). */
    fun withRRIntervals(intervals: List<Int>, recentLimit: Int = 60): LiveState {
        val valid = intervals.filter { it > 0 }
        if (valid.isEmpty()) return copy(rr = intervals, rrSeq = rrSeq + 1)
        val merged = rrRecent + valid
        val capped = if (merged.size > recentLimit) merged.takeLast(recentLimit) else merged
        return copy(rr = intervals, rrSeq = rrSeq + 1, rrRecent = capped)
    }

    /** Blank all live biometric readouts (HR + R-R + the rolling buffer) so a stale heart rate or R-R
     *  strip can't outlive the link. Applied on disconnect alongside the charging/bond clears. Twin of
     *  macOS LiveState.clearBiometrics (PR#191). */
    fun clearedBiometrics(): LiveState = copy(heartRate = null, rr = emptyList(), rrRecent = emptyList(),
                                              streamingLiveHR = false)   // #56: a dropped link is no longer streaming
}
