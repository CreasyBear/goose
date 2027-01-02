import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

/// The subset of WhoopStore the Collector needs. A protocol so tests can inject a spy
/// (WhoopStore is `final`). WhoopStore conforms via the extension below.
/// Not @MainActor — the WhoopStore actor's async methods satisfy the async requirements;
/// a @MainActor SpyStore in tests also conforms (async witnesses hop actors).
public protocol StoreWriting: AnyObject, Sendable {
    @discardableResult
    func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int)
    #if canImport(Compression)
    // The raw outbox exists only where Compression does (see `RawOutbox.swift`); elsewhere raw capture is off.
    func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws
    #endif
}
extension WhoopStore: StoreWriting {}

/// Cadence: flush after this many buffered frames, this many readings, OR this many seconds since the last
/// flush — whichever first. Also flushed explicitly on disconnect/foreground.
public struct CollectorPolicy: Sendable {
    /// The bound for every live reading: it is on the disk once this many wait, so a phone that loses its power at once loses
    /// no more than these.
    public static let readingsPerSave = 5
    /// What waits is stored after so many seconds, also when nothing comes after it.
    public static let longestWait: TimeInterval = 5

    public var maxFrames: Int
    public var maxInterval: TimeInterval
    /// A frame without a reading in it does not count.
    public var maxReadings: Int
    public init(maxFrames: Int, maxInterval: TimeInterval, maxReadings: Int? = nil) {
        self.maxFrames = maxFrames
        self.maxInterval = maxInterval
        self.maxReadings = maxReadings ?? maxFrames
    }
    public static let `default` = CollectorPolicy(maxFrames: 64, maxInterval: 30, maxReadings: readingsPerSave)
}

/// Holds live heart rate while there is no `Collector`: one is made only once the store is open, and the strap
/// does not wait for that. It keeps the newest readings, with the time each one came, and counts what it had to let
/// go. Hand them on with `drain(into:)` as soon as there is a collector.
public struct LiveHold {
    private struct Reading {
        let hr: Int, rr: [Int], contact: StandardHRContact?, family: DeviceFamily?, atRecvMs: Int64
    }

    private let limit: Int
    private var readings: [Reading] = []
    /// What went over the limit, as `.storeNotReady`. `drain` hands it on and starts again at nothing.
    public private(set) var leftOut = LeftOut()

    /// The strap sends one reading a second, so the default is a little over an hour.
    public init(limit: Int = 4096) { self.limit = max(limit, 0) }

    public mutating func add(hr: Int, rr: [Int], contact: StandardHRContact?, family: DeviceFamily?, atRecvMs: Int64) {
        readings.append(Reading(hr: hr, rr: rr, contact: contact, family: family, atRecvMs: atRecvMs))
        let over = readings.count - limit
        guard over > 0 else { return }
        readings.removeFirst(over)
        leftOut.add(.storeNotReady, over)
    }

    /// Gives every reading to `collector` as if it had come now, with the time it did come, and the count with it.
    @MainActor public mutating func drain(into collector: Collector) {
        for reading in readings {
            collector.ingestStandardHR(hr: reading.hr, rr: reading.rr, contact: reading.contact,
                                       family: reading.family, atRecvMs: reading.atRecvMs)
        }
        collector.noteLeftOut(leftOut)
        self = LiveHold(limit: limit)
    }
}

/// Buffers complete (reassembled) frames and periodically persists them:
/// parse → extractStreams → store.insert (DECODED FIRST, durable) →
/// store.enqueueRawBatch (raw, transient outbox) → clear buffer.
/// Because decoded is committed before raw is queued, pruning raw never loses a metric.
@MainActor
public final class Collector {
    private let store: StoreWriting
    /// Concrete store for prune + stats (the StoreWriting seam covers the hot insert/enqueue path;
    /// prune/stats are infrequent so a direct reference is clearer than widening the protocol).
    private let concreteStore: WhoopStore?
    /// The strap whose readings come from now on. What came before and is not stored yet keeps the id it came under. When
    /// the same strap only got another id, by its serial, the store puts those rows under it (`DeviceRegistryStore.idNow`).
    public var deviceId: String {
        didSet {
            guard deviceId != oldValue else { return }
            putAside(for: oldValue)
            // What was learnt about the other strap holds for that one: its word about contact, and how far its clock is off.
            if clockRef == nil { liveClock = LiveClock() }
            lastStdContact = nil
            standardSaid = nil
            if isWaiting { saveSoon() }
        }
    }
    private let policy: CollectorPolicy
    /// Research toggle. When false (DEFAULT) no raw frames are persisted at all — the app is
    /// decoded-only. Injected for tests; backed by UserDefaults in the production init site.
    private let enableRawCapture: Bool
    private let now: () -> Int
    /// The standard-HR host-received lines, summarised — see `LivePersistTrace.StandardHRHostReceivedTrace`.
    private var hostReceived = LivePersistTrace.StandardHRHostReceivedTrace()
    /// Whether the per-sample readout is wanted: the app wires this to the Test Centre's HRV and Connection
    /// modes, and tests set it directly. Read once per sample, a Bool through a closure.
    public var hostReceivedDetail: () -> Bool = { false }
    /// Sees every frame as it arrives, before buffering. The app taps it for its raw IMU session files; nil
    /// leaves ingest untouched.
    public var frameTap: (([UInt8]) -> Void)?
    private let monotonic: () -> TimeInterval

    /// What the strap answered about its clock. Nothing waits for it: each live reading says the strap's time itself, and
    /// `liveClock` goes by that. An answer only makes the first readings exact to the second.
    public var clockRef: ClockRef? {
        didSet {
            liveClock = LiveClock(answered: clockRef.flatMap { $0.source == .strapAnswer ? $0.wall - $0.device : nil })
        }
    }
    private var liveClock = LiveClock()
    /// Strap family for the LIVE decode path. WHOOP 4.0 (default) parses the 4.0 envelope; 5/MG
    /// parses the puffin envelope (records sit at +4 offsets). Set by BLEManager.configureCollector‐
    /// Family alongside an identity clockRef — 5/MG live timestamps are already real-unix seconds.
    public var family: DeviceFamily = .whoop4
    /// On-demand bounded raw-capture window. ORs into the raw-persist gate so a "capture
    /// activity sample" action can persist raw even when `enableRawCapture` is off. The window's
    /// monotonic deadline auto-expires so a missed stop callback can't leak raw forever.
    private var rawCapture = RawCaptureWindow()
    private typealias LiveFrame = (frame: [UInt8], parsed: ParsedFrame, receivedAt: Int, withoutSkin: Bool)
    /// #47: buffer the (raw frame, pre-parsed, observation wall second) tuple. The raw bytes are still
    /// needed for the raw-capture outbox; the parse is the one the BLE seam already did; `receivedAt` stamps
    /// timestamp-less COMMAND_RESPONSE battery polls at their actual receipt second instead of reusing the
    /// session's initial `ref.wall`.
    /// `withoutSkin`: it came while the standard service said that there was no skin contact.
    private var buffer: [LiveFrame] = []
    /// Rows of another strap than the one whose readings come now. Their write was refused, or had not begun, when the
    /// user changed straps. They keep their strap's id, and each flush offers them again.
    private var ofOtherStraps: [(deviceId: String, rows: Streams, clock: WriteClock)] = []
    /// #1118: strap-log sink for the per-transport R-R census. Optional and defaulted to nil so the
    /// test fakes that construct a Collector are untouched; `BLEManager` wires its own `log`.
    private let log: ((String) -> Void)?
    /// #1635: rows ACCEPTED per stream, handed up so `BLEManager` can tally them per LINK and say which
    /// streams banked when it writes the link epitaph. The counts already exist — `StreamStore.insert`
    /// returns them and the standard-HR path already binds them for its own trace line — so this carries
    /// a measurement that was being discarded, rather than taking a new one.
    private let onBanked: ((BankedCounts) -> Void)?
    /// #1118: last emit of each LIVE census line, unix seconds; 0 = never. Rate-limited — see
    /// `RrEmissionStats.shouldEmitLiveCensus`.
    ///
    /// Lifetime DIVERGES from the Kotlin twin. These reset whenever `BLEManager.bootstrapStore()`
    /// rebuilds the Collector (a store rebuild after unlock, among other paths), so a log can carry an
    /// extra line after one of those. Android keeps its stamps on the process-wide `WhoopBleClient`
    /// singleton, which a device switch mutates rather than rebuilds, so they never reset there.
    /// Harmless either way — a rate-limit on a diagnostic, not a measurement — but a reader comparing
    /// two logs should not have to work out why one has more lines than the other.
    ///
    /// @MainActor isolation makes these safe without a lock; the Kotlin fields are deliberately
    /// unsynchronized instead, since a stale read there costs one duplicate line.
    private var lastStdRrCensusSec: Int = 0
    private var lastRealtimeRrCensusSec: Int = 0

    /// Consecutive live-persist failures per transport, and when each last reported.
    ///
    /// Kept PER TRANSPORT because the standard 0x2A37 path and the puffin REALTIME_DATA path (#1118) fail
    /// independently — a shared counter would let one path's success reset the other's run and report a
    /// persistent failure as a string of first-failures. @MainActor isolation makes these safe without a
    /// lock; the Kotlin twin uses AtomicInteger because its two flushes can run concurrently on the io
    /// scope, and there the count is the load-bearing distinction between a transient and a run.
    private var stdInsertFailures = 0
    private var realtimeInsertFailures = 0
    private var lastStdInsertFailureLogMs: Int64 = 0
    private var lastRealtimeInsertFailureLogMs: Int64 = 0

    /// Standard 0x2A37 HR/RR/contact buffer — the reliable, always-on stream, recorded continuously
    /// (independent of the custom realtime stream or which screen is open).
    private var stdHR: [HRSample] = []
    private var stdRR: [RRInterval] = []
    private var stdContact: [WhoopEvent] = []
    /// The last word about contact that went into the buffer, so that only changes do. See `shouldRecordContact`.
    private var lastStdContact: StandardHRContactSample?
    /// What the standard service said last, for the strap's own live frames: they carry a heart rate and no word about
    /// contact. It holds for `standardHolds` seconds, because Android hands its readings over in batches of up to 30.
    private var standardSaid: (contact: SkinContact, at: Int)?
    private static let standardHolds = 60
    private var batchStartedAt: TimeInterval
    /// How often `save` ran, and the save that comes when nothing else brings one.
    private var saves = 0
    private var soon: Task<Void, Never>?
    /// When the log last said that a save of the cadence went well, unix seconds.
    private var lastSaveLineSec = 0

    /// How much of what came live became no row since this collector was made, and why.
    public private(set) var sessionLeftOut = LeftOut()
    /// The part of `sessionLeftOut` the strap log has already.
    private var leftOutInLog = LeftOut()

    /// Adds what only the caller can see, such as `LiveHold.leftOut` and `Reassembler.leftOut`.
    public func noteLeftOut(_ other: LeftOut) {
        sessionLeftOut.merge(other)
        logLeftOut(atTheEnd: false)
    }

    /// A reason is said when it first happens, because the app may not live to see the end of the stream, and with
    /// its full count when the stream ends. A line for each reading would push everything else out of the log.
    private func logLeftOut(atTheEnd: Bool) {
        let new = sessionLeftOut.growth(since: leftOutInLog)
        guard atTheEnd || LeftOutReason.allCases.contains(where: { new.count($0) > 0 && leftOutInLog.count($0) == 0 })
        else { return }
        new.logLines("Live").forEach { log?($0) }
        leftOutInLog = sessionLeftOut
    }

    /// Puts what is not stored yet aside for `owner`.
    private func putAside(for owner: String) {
        if !buffer.isEmpty {
            let read = readLive(buffer)
            for frame in read.rows.leftOutFrames { sessionLeftOut.add(frame.reason, 1) }
            buffer = []
            keepAside(read.rows, of: owner, clock: read.clock)
        }
        keepAside(standardRows, of: owner, clock: .phoneReceipt)
        stdHR = []; stdRR = []; stdContact = []
    }

    private func keepAside(_ rows: Streams, of owner: String, clock: WriteClock) {
        if !rows.isEmpty { ofOtherStraps.append((owner, rows, clock)) }
    }

    /// Offers the rows of other straps to the store again. From the first that it refuses on they wait for the next time.
    private func storeOtherStraps() async {
        let offered = ofOtherStraps
        ofOtherStraps = []
        for (place, other) in offered.enumerated() {
            do {
                let inserted = try await store.insert(other.rows, deviceId: other.deviceId, clock: other.clock)
                onBanked?(inserted)
            } catch let handoff as StandardHRHandoff {
                noteHandoff(handoff)
            } catch {
                ofOtherStraps.insert(contentsOf: offered[place...], at: 0)
                saveSoon()
                return
            }
        }
    }

    /// Takes over what `old` has not stored, when the store was opened again and this collector replaces it. Its
    /// writes may have been refused, and its buffers go with it. Another strap's rows keep that strap's id.
    public func takeOver(from old: Collector) {
        if old.deviceId == deviceId {
            stdHR.insert(contentsOf: old.stdHR, at: 0)
            stdRR.insert(contentsOf: old.stdRR, at: 0)
            stdContact.insert(contentsOf: old.stdContact, at: 0)
            buffer.insert(contentsOf: old.buffer, at: 0)
            if lastStdContact == nil { lastStdContact = old.lastStdContact }
            old.stdHR = []; old.stdRR = []; old.stdContact = []; old.buffer = []
        } else {
            old.putAside(for: old.deviceId)
        }
        ofOtherStraps.insert(contentsOf: old.ofOtherStraps, at: 0)
        old.ofOtherStraps = []
        sessionLeftOut.merge(old.sessionLeftOut)
        leftOutInLog.merge(old.leftOutInLog)
        logLeftOut(atTheEnd: false)
        if isWaiting { saveSoon() }
    }

    // MARK: - When it stores

    private var isWaiting: Bool {
        !(ofOtherStraps.isEmpty && stdHR.isEmpty && stdRR.isEmpty && stdContact.isEmpty)
            || buffer.contains { holdsLiveReading($0.parsed) }
    }

    /// Readings of this strap that are only in memory, of both services together: the bound is for all that a phone can lose.
    private var readingsThatWait: Int {
        stdHR.count + stdContact.count + buffer.lazy.filter { holdsLiveReading($0.parsed) }.count
    }

    /// Stores what waits, of both services.
    private func save() {
        saves += 1
        Task { @MainActor in
            await self.flush()
            await self.flushStandardHR(reason: .cadence)
        }
    }

    /// Stores what waits when the strap sends nothing more: the app can be stopped at any time. A store that refuses is asked
    /// less and less often, up to once a minute.
    private func saveSoon() {
        // A collector that is to store only when it is told to has no end to its interval.
        guard policy.maxInterval.isFinite, soon == nil else { return }
        let before = saves
        let wait = CollectorPolicy.longestWait * Double(1 + min(max(stdInsertFailures, realtimeInsertFailures), 11))
        soon = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
            guard let self else { return }
            self.soon = nil
            guard self.isWaiting else { return }
            // After a save, what waits now has not waited long.
            if self.saves == before { self.save() } else { self.saveSoon() }
        }
    }

    /// The per-stream accepted-row counts `StreamStore.insert` returns, named so the closure that carries
    /// them is readable at both ends.
    public typealias BankedCounts = (hr: Int, rr: Int, events: Int, battery: Int,
                              spo2: Int, skinTemp: Int, resp: Int, gravity: Int)

    public init(store: StoreWriting, deviceId: String,
         policy: CollectorPolicy = .default,
         enableRawCapture: Bool = false,
         log: ((String) -> Void)? = nil,
         onBanked: ((BankedCounts) -> Void)? = nil,
         now: @escaping () -> Int = { Int(Date().timeIntervalSince1970) },
         monotonic: @escaping () -> TimeInterval = { Date().timeIntervalSinceReferenceDate }) {
        self.store = store; self.deviceId = deviceId; self.policy = policy
        self.enableRawCapture = enableRawCapture
        self.log = log
        self.onBanked = onBanked
        self.now = now; self.monotonic = monotonic
        self.batchStartedAt = monotonic()
        self.concreteStore = store as? WhoopStore
    }

    /// Light storage summary for the UI. nil if there's no concrete store or the read throws.
    public func storageStats() async -> (decodedRows: Int, rawBatches: Int, rawBytes: Int)? {
        guard let s = concreteStore else { return nil }
        return try? await s.storageStats()
    }

    /// Decoded history rows in a stable long-form CSV for arbitrary user-selected export windows.
    public func historySensorsCSV(from: Int, to: Int) async -> Data {
        guard let store = concreteStore, from <= to else { return Data("stream,unix_s,v1,v2,v3,v4\n".utf8) }
        let limit = min(max(to - from + 1, 1) * 4, 1_000_000)
        async let hr = try? store.hrSamples(deviceId: deviceId, from: from, to: to, limit: limit)
        async let battery = try? store.batterySamples(deviceId: deviceId, from: from, to: to, limit: limit)
        async let spo2 = try? store.spo2Samples(deviceId: deviceId, from: from, to: to, limit: limit)
        async let temp = try? store.skinTempSamples(deviceId: deviceId, from: from, to: to, limit: limit)
        async let steps = try? store.stepSamples(deviceId: deviceId, from: from, to: to, limit: limit)
        async let resp = try? store.respSamples(deviceId: deviceId, from: from, to: to, limit: limit)
        async let gravity = try? store.gravitySamples(deviceId: deviceId, from: from, to: to, limit: limit)
        var lines = ["stream,unix_s,v1,v2,v3,v4"]
        lines += await (hr ?? []).map { "heart_rate,\($0.ts),\($0.bpm),,," }
        lines += await (battery ?? []).map { "battery,\($0.ts),\($0.soc.map { String($0) } ?? ""),\($0.mv.map { String($0) } ?? ""),," }
        lines += await (spo2 ?? []).map { "spo2_raw,\($0.ts),\($0.red),\($0.ir),," }
        lines += await (temp ?? []).map { "skin_temp_raw,\($0.ts),\($0.raw),\($0.aux1Raw.map { String($0) } ?? ""),\($0.aux2Raw.map { String($0) } ?? "")," }
        lines += await (steps ?? []).map { "steps,\($0.ts),\($0.counter),\($0.activityClass.map { String($0) } ?? ""),," }
        lines += await (resp ?? []).map { "resp_raw,\($0.ts),\($0.raw),,," }
        lines += await (gravity ?? []).map { "gravity,\($0.ts),\($0.x),\($0.y),\($0.z),\($0.dynAccel.map { String($0) } ?? "")" }
        return Data((lines.joined(separator: "\n") + "\n").utf8)
    }

    /// Max persisted HR sample ts (the biometric "data frontier" for the stuck-strap watchdog).
    /// nil if there's no concrete store or nothing persisted yet. Mirrors storageStats().
    public func latestHRSampleTs() async -> Int? {
        guard let s = concreteStore else { return nil }
        return try? await s.latestHRSampleTs(deviceId: deviceId)
    }

    /// Recent gravity samples for the inactivity reminder (#419): the strap's motion over `[from, to]`,
    /// the input to the shipped `SedentaryDetector`. Empty if there's no concrete store or the read
    /// throws. Mirrors latestHRSampleTs() — the BLE offload hook reads gravity through the Collector
    /// because the Collector owns the concrete store.
    public func recentGravity(from: Int, to: Int, limit: Int = 100_000) async -> [GravitySample] {
        guard let s = concreteStore else { return [] }
        return (try? await s.gravitySamples(deviceId: deviceId, from: from, to: to, limit: limit)) ?? []
    }

    /// Apply the raw-retention policy. Returns rows pruned (0 if no concrete store).
    @discardableResult
    public func prune() async -> Int {
        #if canImport(Compression)
        guard let s = concreteStore else { return 0 }
        return (try? await s.pruneRaw(now: now(),
                                keepWindowSeconds: PrunePolicy.keepWindowSeconds,
                                maxUnsyncedBytes: PrunePolicy.maxUnsyncedBytes)) ?? 0
        #else
        return 0   // no raw outbox without Compression, so nothing to prune
        #endif
    }

    /// Parse-then-buffer shim (#47). Kept for callers/tests that pass raw bytes; the live seam calls
    /// `ingest(frame:parsed:)` with the parse it already did.
    public func ingest(_ frame: [UInt8], receivedAt: Int? = nil) {
        let receipt = receivedAt ?? now()
        ingest(frame: frame, parsed: parseFrame(frame, family: family), receivedAt: receipt)
    }

    /// Buffer one complete frame + its pre-parsed decode (synchronous: preserves delegate arrival order).
    /// Auto-flushes via a detached Task when the cadence threshold is hit (flush is async). (#47)
    /// An event of a running sync comes here as well as to the `Backfiller`, because nobody knows whether the strap sends it
    /// again when the link drops. The store has it once.
    public func ingest(frame: [UInt8], parsed: ParsedFrame, receivedAt: Int? = nil) {
        let receipt = receivedAt ?? now()
        #if DEBUG
        assert(parsed == parseFrame(frame, family: family),
               "Collector.ingest: threaded ParsedFrame != fresh parse (#47 parse-once invariant)")
        #endif
        frameTap?(frame)
        let withoutSkin = standardSaid.map { !$0.contact.hasHeart && abs(receipt - $0.at) <= Self.standardHolds } ?? false
        buffer.append((frame, parsed, receipt, withoutSkin))
        if buffer.count >= policy.maxFrames || (monotonic() - batchStartedAt) >= policy.maxInterval
            || (policy.maxReadings < policy.maxFrames && readingsThatWait >= policy.maxReadings) {
            save()
        } else if holdsLiveReading(parsed) {
            saveSoon()
        }
    }

    private func readLive(_ batch: [LiveFrame]) -> (rows: Streams, clock: WriteClock) {
        var rows = extractStreams(batch.map(\.parsed), receivedAt: batch.map(\.receivedAt), clock: &liveClock, family: family,
                                  withoutSkin: Set(batch.indices.filter { batch[$0].withoutSkin }))
        rows.isOnlyCopy = true
        return (rows, liveClock.offset != 0 ? .strapClockCorrected : .strapClockRaw)
    }

    /// Persist + queue everything buffered. No-op when empty.
    /// Buffer is snapshotted and cleared SYNCHRONOUSLY before the first await so that any
    /// concurrent ingest() calls during persistence accumulate into the NEXT batch cleanly.
    public func flush() async {
        await storeOtherStraps()
        guard !buffer.isEmpty else { return }
        // SNAPSHOT + CLEAR before any await: decoded-before-raw ordering AND the
        // buffer-snapshot-before-await invariant are both satisfied here.
        let batch = buffer, owner = deviceId
        buffer.removeAll(keepingCapacity: true)

        let frames = batch.map(\.frame)         // still needed for the raw-capture outbox
        let (streams, timeSource) = readLive(batch)   // #47: the seam already decoded these — don't re-parse
        let offset = liveClock.offset
        // #1118: the SECOND live transport. `flushStandardHR` stamps a beat at the second it arrived over
        // 0x2A37; this one stamps it from the strap's own record clock. The same beat reaching both lands
        // on two different seconds, which no same-second de-dup can collapse — the signature every
        // affected night prints as `crossSecondOverCount`.
        if !streams.rr.isEmpty {
            let nowSec = now()
            if RrEmissionStats.shouldEmitLiveCensus(lastEmitSec: lastRealtimeRrCensusSec, nowSec: nowSec) {
                lastRealtimeRrCensusSec = nowSec
                let census = RrEmissionStats.compute(streams.rr.map { (ts: $0.ts, rrMs: $0.rrMs) })
                log?(RrEmissionStats.logLine(path: "live-realtime", offered: streams.rr.count,
                                             inserted: nil, census))
            }
        }
        do {
            let inserted = try await store.insert(streams, deviceId: owner, clock: timeSource)   // DECODED FIRST (durable)
            realtimeInsertFailures = 0
            onBanked?(inserted)
            // Counted once the batch is stored: a batch that was refused is read again.
            for frame in streams.leftOutFrames { sessionLeftOut.add(frame.reason, 1) }
            logLeftOut(atTheEnd: false)
        } catch {
            // Re-buffer at the front so these frames (and their parses) are retried on the next cadence. When the user
            // changed straps meanwhile, the buffer is the other strap's.
            if owner == deviceId {
                buffer.insert(contentsOf: batch, at: 0)
            } else {
                for frame in streams.leftOutFrames { sessionLeftOut.add(frame.reason, 1) }
                keepAside(streams, of: owner, clock: timeSource)
            }
            // Swallowing this made the census above read like success: a store rejecting everything still
            // reported what was OFFERED, with nothing to say none of it landed.
            realtimeInsertFailures += 1
            saveSoon()
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            if LivePersistTrace.shouldEmitLiveInsertFailure(lastEmitMs: lastRealtimeInsertFailureLogMs,
                                                            nowMs: nowMs) {
                lastRealtimeInsertFailureLogMs = nowMs
                log?(LivePersistTrace.liveInsertFailedLine(
                    transport: "live-realtime", errorName: String(describing: type(of: error)),
                    message: error.localizedDescription, hrFrames: streams.hr.count,
                    rrFrames: streams.rr.count, consecutiveFailures: realtimeInsertFailures))
            }
            return
        }
        // Reset only after a successful insert so the interval trigger keeps firing if
        // inserts fail (batchStartedAt must NOT advance on a failed drain).
        batchStartedAt = monotonic()
        // RAW SECOND (transient outbox), only when the research toggle is ON. Default OFF →
        // decoded-only, no raw is stored. Failure is non-fatal — decoded is already durable.
        #if canImport(Compression)
        guard enableRawCapture || rawCapture.isActive(at: monotonic()) else { return }
        let wall = now()
        let tsValues = streams.hr.map(\.ts) + streams.rr.map(\.ts)
            + streams.events.map(\.ts) + streams.battery.map(\.ts)
        let meta = RawBatchMeta(
            batchId: UUID().uuidString, deviceId: owner, clockRef: ClockRef(device: wall - offset, wall: wall),
            capturedAt: wall,
            startTs: tsValues.min() ?? wall, endTs: tsValues.max() ?? wall,
            frameCount: frames.count, byteSize: frames.reduce(0) { $0 + $1.count })
        do { try await store.enqueueRawBatch(meta, frames: frames) } catch {
            // No reading is lost: they were stored above. The research copy of the frames is.
            log?("Live: the raw copy of \(frames.count) frame(s) could not be kept; their readings are stored")
        }
        #endif
    }

    // MARK: - Standard 0x2A37 HR/RR (continuous recording)

    /// A standard Heart Rate Measurement carries no timestamp; derive its second from the host's
    /// notification receipt. Stored once `CollectorPolicy.readingsPerSave` of them wait, or after `longestWait`.
    public func ingestStandardHR(hr: Int, rr: [Int], contact: StandardHRContact? = nil,
                          family: DeviceFamily? = nil, atRecvMs recvMs: Int64) {
        let reading = StandardHRReading(recvMs: recvMs, bpm: hr, rr: rr, contact: contact)
        // The last word is advanced here rather than at flush, because the event travels in the buffer until it
        // persists: a failed insert re-inserts it at the front, so nothing has to be unwound.
        let made = StandardHRMapping.rows(of: [reading], channel: StandardHRMapping.channel(family), before: lastStdContact)
        let rows = made.streams
        lastStdContact = made.contact
        noteContact(of: reading)
        stdHR += rows.hr
        stdRR += rows.rr
        stdContact += rows.events
        // One line a minute, not one a second: a refusal is written at once, the routine ones are counted, and
        // the full per-sample readout comes back while a Test Centre mode is on (`hostReceivedDetail`).
        for line in hostReceived.record(
            .init(hostUnixSeconds: reading.ts,
                  acceptedHRRows: rows.hr.count, acceptedRRRows: rows.rr.count,
                  rejectedHRRows: 1 - rows.hr.count, rejectedRRRows: rr.count - rows.rr.count,
                  pendingHRRows: stdHR.count, pendingRRRows: stdRR.count),
            detailed: hostReceivedDetail()) {
            log?(line)
        }
        // Beats do not count: they come with a heart rate. On a table no row comes after the word about contact that fills the
        // buffer, so nothing waits longer than `longestWait` by the readings' own times either.
        guard policy.maxInterval.isFinite,
              let oldest = [stdHR.first?.ts, stdRR.first?.ts, stdContact.first?.ts].compactMap({ $0 }).min() else { return }
        if readingsThatWait >= policy.maxReadings || Double(reading.ts - oldest) >= CollectorPolicy.longestWait {
            save()
        } else {
            saveSoon()
        }
    }

    /// What waits from the standard service. Such a strap may keep no history, so nobody else has it.
    private var standardRows: Streams {
        var rows = Streams(hr: stdHR, rr: stdRR, events: stdContact)
        rows.isOnlyCopy = true
        return rows
    }

    /// For a reading of the standard service that somebody else stores, as Android does with `live.storeReadings`.
    public func noteContact(of reading: StandardHRReading) {
        standardSaid = (SkinContact(reading.contact), reading.ts)
    }

    /// A standard-HR writer can take responsibility even though it could not insert.
    /// It owns the retry or has already accounted for the loss. Rebuffering here would
    /// duplicate the batch, bypass the queue bound, or revive an erased device.
    public enum StandardHRHandoff: Error {
        case waiting, omitted, removed
    }

    private func noteHandoff(_ result: StandardHRHandoff) {
        if result != .removed { stdInsertFailures += 1 }
    }

    /// Persist the buffered standard HR/RR/contact. Retry failures still owned by this collector.
    public func flushStandardHR(reason: LivePersistTrace.StandardHRFlushReason = .explicit) async {
        // The stream is ending, not just filling: write the window so far, or the last minute of a session
        // leaves with the process. A cadence flush is mid-stream and keeps counting.
        if reason != .cadence, reason != .explicit {
            for line in hostReceived.close() { log?(line) }
            logLeftOut(atTheEnd: true)
        }
        await storeOtherStraps()
        guard !stdHR.isEmpty || !stdRR.isEmpty || !stdContact.isEmpty else { return }
        let rows = standardRows, hr = stdHR, rr = stdRR, contact = stdContact, owner = deviceId
        stdHR.removeAll(keepingCapacity: true)
        stdRR.removeAll(keepingCapacity: true)
        stdContact.removeAll(keepingCapacity: true)
        // One line a minute for the cadence, not one for every save. A save that fails always has its line.
        let isLogged = reason != .cadence || hostReceivedDetail() || abs(now() - lastSaveLineSec) >= 60
        if isLogged {
            lastSaveLineSec = now()
            log?(LivePersistTrace.standardHRFlushAttemptLine(
                reason: reason, offeredHRRows: hr.count, offeredRRRows: rr.count))
        }
        // #1118: census this batch BEFORE it is stored, exactly as the historical path does, so a strap
        // log carries one `ratioRep` per transport. If each transport reports ~1.0 while the stored night
        // reads 2.77, the over-count is the UNION of the transports and no single decoder is at fault —
        // which is the question this instrumentation exists to settle.
        if !rr.isEmpty {
            let nowSec = now()
            if RrEmissionStats.shouldEmitLiveCensus(lastEmitSec: lastStdRrCensusSec, nowSec: nowSec) {
                lastStdRrCensusSec = nowSec
                let census = RrEmissionStats.compute(rr.map { (ts: $0.ts, rrMs: $0.rrMs) })
                // `inserted` is NIL, not echoed from `offered`: the store's conflict key decides that and
                // this census runs before the insert. The line renders `inserted=n/a`.
                log?(RrEmissionStats.logLine(path: "live-standard", offered: rr.count,
                                             inserted: nil, census))
            }
        }
        do {
            let inserted = try await store.insert(rows, deviceId: owner, clock: .phoneReceipt)
            stdInsertFailures = 0
            onBanked?(inserted)
            if isLogged {
                log?(LivePersistTrace.standardHRFlushSucceededLine(
                    reason: reason, offeredHRRows: hr.count, offeredRRRows: rr.count,
                    insertedHRRows: inserted.hr, insertedRRRows: inserted.rr))
            }
        } catch let handoff as StandardHRHandoff {
            noteHandoff(handoff)
        } catch {
            if owner == deviceId {
                stdHR.insert(contentsOf: hr, at: 0)
                stdRR.insert(contentsOf: rr, at: 0)
                stdContact.insert(contentsOf: contact, at: 0)
            } else {
                keepAside(rows, of: owner, clock: .phoneReceipt)
            }
            stdInsertFailures += 1
            saveSoon()
            log?(LivePersistTrace.standardHRRebufferedForRetryLine(
                reason: reason, attemptedHRRows: hr.count, attemptedRRRows: rr.count,
                pendingHRRows: stdHR.count, pendingRRRows: stdRR.count,
                consecutiveFailures: stdInsertFailures))
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            if LivePersistTrace.shouldEmitLiveInsertFailure(lastEmitMs: lastStdInsertFailureLogMs,
                                                            nowMs: nowMs) {
                lastStdInsertFailureLogMs = nowMs
                log?(LivePersistTrace.liveInsertFailedLine(
                    transport: "live-standard", errorName: String(describing: type(of: error)),
                    message: error.localizedDescription, hrFrames: hr.count, rrFrames: rr.count,
                    consecutiveFailures: stdInsertFailures))
            }
        }
    }

    // MARK: - On-demand raw capture

    /// Open a bounded raw-capture window so the next flushes persist raw even with the global
    /// research toggle off. Auto-expires at the (clamped) monotonic deadline.
    public func beginRawCapture(seconds: TimeInterval) {
        rawCapture.open(at: monotonic(), duration: seconds)
    }

    /// Flush WHILE the window is still active so the just-captured frames get persisted as raw,
    /// THEN close the window.
    public func endRawCapture() async {
        await flush()
        rawCapture.close()
    }
}
