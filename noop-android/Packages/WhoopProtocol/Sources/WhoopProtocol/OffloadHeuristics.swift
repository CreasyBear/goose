import Foundation

/// Decides when a completed sync that handed over only the strap's console/diagnostic output (no sensor
/// records) is sustained enough to warn that the strap's clock has lost sync and it isn't banking to flash
/// (#77 / #91 / #120). A SINGLE empty cycle is common on a perfectly healthy strap — the strap can hand
/// back a console-only window, especially under heavy live-HR polling — so warning on one cycle
/// false-alarms users whose clock is fine (#126). We require CONSECUTIVE empty cycles; any cycle that banks
/// real sensor records clears the streak. Pure value type -> unit-testable without a CoreBluetooth seam.
public struct EmptySyncTracker: Sendable, Equatable {
    /// Consecutive console-only completed syncs before the clock-lost banner shows. 3 (not 1): a genuinely
    /// un-banking strap is console-only on EVERY cycle, so 3 is reached within minutes, while a transient
    /// empty cycle amid healthy ones never accumulates.
    public let threshold: Int
    public private(set) var consecutiveEmptySyncs = 0

    public init(threshold: Int = 3) { self.threshold = threshold }

    /// Record a COMPLETED (HISTORY_COMPLETE) offload. `bankedSensorRecords` = the strap handed over real
    /// sensor records this cycle (decoded, or undecodable-but-archived — either way the clock is banking).
    /// `consoleOnly` = it handed over only diagnostic frames and no sensor records. Returns true only once
    /// emptiness is SUSTAINED (>= threshold consecutive console-only cycles) — the caller shows the
    /// "clock has lost sync" banner only then. Any banking cycle, or a caught-up cycle with nothing to
    /// offload, clears the streak.
    public mutating func recordCompletedSync(bankedSensorRecords: Bool, consoleOnly: Bool) -> Bool {
        guard consoleOnly, !bankedSensorRecords else {
            consecutiveEmptySyncs = 0
            return false
        }
        consecutiveEmptySyncs += 1
        return consecutiveEmptySyncs >= threshold
    }
}

/// #580: a connected WHOOP 5/MG whose firmware acks SEND_HISTORICAL_DATA but emits ZERO type-0x2F
/// offload frames. Live HR streams fine over the standard 0x2A37 profile, but the historical offload is
/// empty, so every session runs the 60s idle watchdog out to a "timeout" and surfaces the WHOOP-4
/// "strap went quiet" sync error — even though nothing is wrong, the 5/MG history offload is simply
/// experimental/unsupported on that firmware. Worse, the empty offload leaves the link idle, so the
/// 120s liveness watchdog can bounce-disconnect/rescan every ~2 min in a thrash loop.
///
/// This pure tracker counts CONSECUTIVE empty 5/MG offloads (a timeout with no offload frames and no
/// rows persisted). Once `quietThreshold` is reached it reports the strap as "history-empty" so the
/// caller can (a) surface an honest "connected, history sync experimental on 5.0" state instead of a
/// sync error, and (b) back off the bounce loop. Any offload that DOES hand over real records clears the
/// streak — so a strap that later starts banking recovers immediately. Value type -> unit-testable
/// (Whoop5EmptyOffloadTrackerTests) without a CoreBluetooth seam. Mirrored on Android.
public struct Whoop5EmptyOffloadTracker: Sendable, Equatable {
    /// Consecutive empty 5/MG offloads before we treat the strap as history-empty (experimental). 2 (not
    /// 1): the very first offload after connect can race the strap waking its flash, so one empty cycle is
    /// noise; two in a row is the firmware genuinely not serving history.
    public let quietThreshold: Int

    public private(set) var consecutiveEmpty = 0
    /// True once `quietThreshold` consecutive empty offloads have been seen — the link is up + live HR is
    /// flowing but the 5/MG history offload is empty. Drives the honest home-state flag AND the bounce
    /// backoff. Cleared the moment any offload banks real records.
    public private(set) var historyEmpty = false

    public init(quietThreshold: Int = 2) { self.quietThreshold = quietThreshold }

    /// Record a completed/timed-out 5/MG offload. `bankedRecords` = this offload routed real offload
    /// frames / persisted rows (the strap IS handing over history). Returns true if THIS call freshly
    /// crossed the threshold (so the caller can log/surface once). A banking offload resets everything.
    public mutating func recordOffload(bankedRecords: Bool) -> Bool {
        guard !bankedRecords else {
            consecutiveEmpty = 0
            historyEmpty = false
            return false
        }
        consecutiveEmpty += 1
        if !historyEmpty && consecutiveEmpty >= quietThreshold {
            historyEmpty = true
            return true     // freshly crossed — caller logs/surfaces once
        }
        return false
    }

    /// Clear all suspicion — a fresh connect, or the user explicitly re-requested a sync. Lets a strap
    /// that starts banking (or a transient empty spell) recover without waiting out the streak.
    public mutating func reset() {
        consecutiveEmpty = 0
        historyEmpty = false
    }
}

/// Decides whether a backfill session that ended on the 60s IDLE cap (not a true HISTORY_COMPLETE)
/// should immediately re-kick another offload instead of tearing down to wait the 15-min periodic floor
/// (#364).
///
/// Pure + value-typed so the decision is unit-testable without a CoreBluetooth seam (Backfill
/// ContinuationTests). Mirrored byte-for-behaviour on Android (WhoopBleClient.shouldAutoContinue).
public struct BackfillContinuation: Sendable {
    /// Hard cap on consecutive auto-continues per connection (resets on disconnect).
    public static let defaultMaxAutoContinues = 24
    /// How far ahead the strap must be (seconds) before "more backlog remains" is real, not clock noise.
    public static let defaultBehindGapSeconds = 300
    /// #928: how far past the WALL CLOCK the strap-reported "newest" may sit before it is implausible.
    public static let defaultFutureSkewSeconds = 48 * 3600

    /// #1598: may a GET_CLOCK correlation be chased and DERIVED for this family? WHOOP 4.0 only.
    /// It allows the guess as well, and a guess moves no record any more: ask `asksForClock`. Goes when no phone calls it.
    public static func derivesClockCorrelation(_ family: DeviceFamily) -> Bool { family == .whoop4 }

    /// How often a strap is asked for its clock on one connection: at connect, and three times more.
    public static let clockAsksPerLink = 4

    /// Whether to ask the strap for its clock now, a WHOOP 4.0 or a 5/MG. Only its own answer counts as read: after a
    /// guess it is still asked. `timesAsked` counts every request on this connection, the one at connect too.
    public static func asksForClock(isRead: Bool, timesAsked: Int) -> Bool {
        !isRead && timesAsked < clockAsksPerLink
    }

    /// #1012: is the strap-reported "newest banked record" FUTURE-dated beyond the skew allowance — more
    /// than `futureSkewSeconds` past the wall clock?
    public static func isFutureDatedNewest(_ strapNewestTs: Int?, wallNowUnix: Int,
                                           futureSkewSeconds: Int = defaultFutureSkewSeconds) -> Bool {
        guard let n = strapNewestTs else { return false }
        return n > wallNowUnix + futureSkewSeconds
    }

    /// `stillConnected`: link up + command channel usable. `strapNewestTs`: newest record the strap holds
    /// (GET_DATA_RANGE). `ourFrontierTs`: newest record WE'VE persisted (max HR ts). `wallNowUnix`: the
    /// REAL wall clock at decision time (#928 future-clock plausibility check; passed in so the predicate
    /// stays pure). `lastTrimAdvanced`: the just-ended session moved the trim cursor. `consecutiveCount`:
    /// auto-continues already done this connection. Returns true to immediately re-kick beginBackfill;
    /// false to tear down to the floor.
    public static func shouldAutoContinue(stillConnected: Bool,
                                          strapNewestTs: Int?,
                                          ourFrontierTs: Int?,
                                          wallNowUnix: Int,
                                          persistedSensorRows: Bool = false,
                                          lastTrimAdvanced: Bool,
                                          consecutiveCount: Int,
                                          historyComplete: Bool = false,
                                          maxAutoContinues: Int = defaultMaxAutoContinues,
                                          behindGapSeconds: Int = defaultBehindGapSeconds,
                                          futureSkewSeconds: Int = defaultFutureSkewSeconds) -> Bool {
        guard stillConnected else { return false }
        guard consecutiveCount < maxAutoContinues else { return false }
        guard lastTrimAdvanced else { return false }
        guard persistedSensorRows else { return false }
        if historyComplete { return false }
        let futureDated = isFutureDatedNewest(strapNewestTs, wallNowUnix: wallNowUnix,
                                              futureSkewSeconds: futureSkewSeconds)
        let plausibleNewest = futureDated ? nil : strapNewestTs
        if let newest = plausibleNewest, let frontier = ourFrontierTs, (newest - frontier) > behindGapSeconds {
            return true
        }
        if futureDated { return false }
        return persistedSensorRows
    }
}
