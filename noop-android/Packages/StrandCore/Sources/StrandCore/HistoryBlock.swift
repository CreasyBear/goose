import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

/// Durable coverage of one source's exact ordered frames. Construction stays inside StrandCore.
/// A receipt proves persistence only. It cannot by itself authorize a trim.
public struct HistoryBlockReceipt: Equatable, Sendable {
    public let source: String
    public let digest: String
    public let generation: Int
    public let attempt: UUID
    public let sequence: Int
    public let revision: Int
    public let rows: [String: Int]
    public let frameCount: Int
    public let end: [UInt8]

    static func revisionKey(for source: String) -> String {
        "history.revision." + ChargeModelHash.sha256Hex(source)
    }

    static func blockDigest(frames: [[UInt8]], end: [UInt8]) -> String {
        ChargeModelHash.sha256Hex((frames + [end]).map { Data($0).base64EncodedString() }.joined(separator: ","))
    }

    static func persist(store: BackfillStoreWriting, source: String, frames: [[UInt8]],
                        rows: [String: Int], generation: Int, attempt: UUID, sequence: Int,
                        end: [UInt8]) async throws -> Self {
        guard !source.isEmpty, sequence > 0, end.isEmpty || end.count == 8 else { throw Failure.invalidScope }
        try Task.checkCancellation()
        let digest = Self.blockDigest(frames: frames, end: end)
        let key = Self.revisionKey(for: source)
        let pending = end.isEmpty ? nil : [key, attempt.uuidString, String(generation), String(sequence), digest, end.hexLower]
            .joined(separator: ".")
        let revision = try await store.recordHistoryReceipt(Entry(key: key, pending: pending, sequence: sequence))
        guard revision > 0 else { throw Failure.invalidRevision }
        return Self(source: source, digest: digest, generation: generation, attempt: attempt,
                    sequence: sequence, revision: revision, rows: rows, frameCount: frames.count, end: end)
    }

    /// Transaction 2 wrapper: atomically commits this block's `HistoryBlockReceipt`, advances
    /// `WhoopStore.strapTrimCursor`, and clears any persisted hold / candidate state inside one durable
    /// SQLite transaction guarded by `permit` and optional `expectedPriorReceipt`.
    static func persistClearingHold(
        store: BackfillStoreWriting,
        source: String,
        frames: [[UInt8]],
        rows: [String: Int],
        generation: Int,
        attempt: UUID,
        sequence: Int,
        end: [UInt8],
        trimCursor: Int,
        clearHoldCursors: [String],
        clearStateKey: String?,
        expectedPriorReceipt: ExpectedPriorReceiptCheck?,
        permit: HistoryCommitPermit?
    ) async throws -> Self {
        guard !source.isEmpty, sequence > 0, end.count == 8 else { throw Failure.invalidScope }
        try Task.checkCancellation()
        let digest = Self.blockDigest(frames: frames, end: end)
        let key = Self.revisionKey(for: source)
        let pending = [key, attempt.uuidString, String(generation), String(sequence), digest, end.hexLower]
            .joined(separator: ".")
        let revision = try await store.commitHistoryBlockClearingHold(
            Entry(key: key, pending: pending, sequence: sequence),
            trimCursor: trimCursor,
            clearHoldCursors: clearHoldCursors,
            clearStateKey: clearStateKey,
            expectedPriorReceipt: expectedPriorReceipt,
            permit: permit
        )
        guard revision > 0 else { throw Failure.invalidRevision }
        return Self(source: source, digest: digest, generation: generation, attempt: attempt,
                    sequence: sequence, revision: revision, rows: rows, frameCount: frames.count, end: end)
    }

    /// Metadata for a single commit. Only the core can construct a journal entry.
    public struct Entry: Equatable, Sendable {
        fileprivate let key: String
        fileprivate let pending: String?
        let sequence: Int
    }

    fileprivate enum Failure: Error, Equatable, Sendable { case invalidRevision, invalidScope }
}

extension WhoopStore {
    /// Allocate the revision and journal its pending token in one durable transaction. A replay
    /// has no token, and neither path advances the strap's trim cursor.
    public func recordHistoryReceipt(_ entry: HistoryBlockReceipt.Entry) async throws -> Int {
        try await recordDurableHistoryReceipt(key: entry.key, pendingToken: entry.pending)
    }

    /// Transaction 2: atomically validate `permit` & optional `expectedPriorReceipt`, commit receipt +
    /// `strap_trim`, and delete persisted hold & candidate state inside one `durableWrite` transaction.
    public func commitHistoryBlockClearingHold(
        _ entry: HistoryBlockReceipt.Entry,
        trimCursor: Int,
        clearHoldCursors: [String],
        clearStateKey: String?,
        expectedPriorReceipt: ExpectedPriorReceiptCheck?,
        permit: HistoryCommitPermit?
    ) async throws -> Int {
        try await commitDurableHistoryBlockAtomically(
            revisionKey: entry.key,
            pendingToken: entry.pending,
            trimCursor: trimCursor,
            clearHoldCursors: clearHoldCursors,
            clearStateKey: clearStateKey,
            expectedPriorReceipt: expectedPriorReceipt,
            permit: permit
        )
    }

    /// Verify that `revision` is still the latest durable committed receipt for `source` with exact
    /// matching `(digest, endHex)`.
    public func verifyLatestHistoryReceipt(source: String, revision: Int, digest: String, endHex: String) async throws -> Bool {
        guard !source.isEmpty else { return false }
        return try await verifyLatestDurableHistoryReceipt(
            key: HistoryBlockReceipt.revisionKey(for: source),
            revision: revision,
            digest: digest,
            endHex: endHex
        )
    }
}

/// What a history frame does to the block that is open. `Backfiller` acts on it, and the caller that has to wait
/// for an END asks the same question, so that the two never disagree on which frame closes a block.
public enum HistoryStep: Equatable, Sendable {
    case start
    /// `trim` is nil when the END says no cursor at all.
    case end(unix: UInt32?, trim: UInt32?)
    case complete
    /// A record, and every frame that failed its check: nothing it says about itself counts.
    case record

    public init(_ parsed: ParsedFrame, family: DeviceFamily) {
        switch classifyHistoricalMeta(parsed) {
        case .start: self = .start
        case .end(let unix, let trim): self = .end(unix: unix, trim: trim)
        case .complete: self = .complete
        case .other:
            // Short W5 ENDs can close a chunk without carrying even the first trim word.
            if family == .whoop5, parsed.ok, parsed.typeName == "METADATA",
               parsed.parsed["meta_type"] == .string("HISTORY_END(2)") {
                let unix = parsed.parsed["unix"]?.intValue
                self = .end(unix: unix.map { UInt32(truncatingIfNeeded: $0) }, trim: nil)
            } else {
                self = .record
            }
        }
    }
}

/// Whether a frame that comes while a sync runs belongs to the block that is open. The answers to commands and the live
/// streams do not. Everything else does: history, a frame that failed its check, whose type is not to be trusted either, and
/// a type that nobody has mapped. The strap may free each of them with the block, so the block has to have it.
public func belongsToSync(_ frame: [UInt8], family: DeviceFamily) -> Bool {
    let typeIndex = family == .whoop5 ? 8 : 4
    guard frame.count > typeIndex, verifyFrame(frame, family: family).ok else { return true }
    switch frame[typeIndex] {
    case 35, 36, 37, 38: return false       // commands and their answers
    case 40, 41, 43, 51: return false       // live heart rate, steps, raw data and motion
    default: return true
    }
}

/// One block of history, read: its rows, and every frame that became none, with the reason. The one reading for a
/// sync (`Backfiller`) and for frames that come back from a raw copy (`keep`). Pure, and slow for a long block: make
/// it off the main actor.
public struct HistoryBlock: Sendable {
    /// Each frame once, in the order they came. The strap can send one twice, and its beats would be stored twice: two beats of
    /// one length in one second are told apart only by their place in the block.
    public let frames: [[UInt8]]
    private let originals: [[UInt8]]
    /// `frames`, one by one.
    public let parsed: [ParsedFrame]
    public let decoded: Streams
    /// Every frame that has to be archived before the strap may free the block, in the order it came.
    public let setAside: [[UInt8]]
    /// The ones among them that this version cannot read, which the log names and samples.
    public let rejected: [[UInt8]]
    /// `setAside`, counted by reason.
    public let leftOut: LeftOut
    /// Records of the strap's history that were read: intact, of a layout this version reads, and with a time that can be right.
    public let records: Int
    /// The intact records by layout, such as `v18`, whether this version reads it or not, and the layout of the first one.
    public let layouts: [String: Int], firstLayout: Int?
    /// Intact high-rate records (`isHighRateHistoryFrame`), in the order they came. They are neither rows nor set aside: they go to a
    /// place of their own (`RawHistoryArchive.keepHighRate`) before the strap may free the block.
    public let highRateFrames: [[UInt8]]
    public var highRate: Int { highRateFrames.count }
    private let clock: ClockRef

    /// Only the strap's own answers move a record: `strapTimes`, which has them over all connections, or else the one in `clock`.
    /// `rangeReadUnix` is when the phone read the strap's oldest
    /// and newest. `nowUnix` is the moment no record can be younger than; nil is the phone's clock. `extract` is a
    /// test's reader.
    public init(_ came: [[UInt8]], family: DeviceFamily, clock: ClockRef, oldestUnix: Int?, newestUnix: Int?,
                rangeReadUnix: Int? = nil, nowUnix: Int?, strapTimes: StrapTimes? = nil, subLagInterp: Bool = false,
                extract: Backfiller.Extractor? = nil,
                frameOrigins: [[UInt8]: StrapFrameOrigin] = [:]) {
        var seen: Set<[UInt8]> = []
        let frames = came.filter { seen.insert($0).inserted }
        let parsed = frames.map {
            parseFrame($0, family: family,
                       allowUnfamiliarHistoryWrapperRouting: frameOrigins[$0] == .dataChannel)
        }
        let dating = clock.forDating
        let decoded = extract?(parsed, dating.device, dating.wall, family, oldestUnix, newestUnix)
            ?? extractHistoricalStreams(parsed, deviceClockRef: dating.device, wallClockRef: dating.wall, family: family,
                                        sessionOldestUnix: oldestUnix, sessionNewestUnix: newestUnix,
                                        rangeReadUnix: rangeReadUnix, subLagInterp: subLagInterp, wallNow: nowUnix,
                                        eventClock: LiveClock(answered: dating.wall - dating.device), strapTimes: strapTimes)
        // The reader knows which frames it turned into no row, their time among the reasons; the
        // classifier knows which layouts nothing reads. The ack frees both, so both are kept.
        let reasons = Dictionary(decoded.leftOutFrames.map { ($0.index, $0.reason) }, uniquingKeysWith: { a, _ in a })
        var setAside: [[UInt8]] = [], rejected: [[UInt8]] = [], leftOut = LeftOut(), highRate: [[UInt8]] = []
        var records = 0, layouts: [String: Int] = [:], firstLayout: Int?
        for (index, frame) in frames.enumerated() {
            let read = parsed[index], isRecord = read.ok && read.crcOK != false && read.typeName == "HISTORICAL_DATA"
            if isRecord, let layout = read.parsed["hist_version"]?.intValue {
                layouts["v\(layout)", default: 0] += 1
                firstLayout = firstLayout ?? layout
            }
            let allowUnfamiliar = frameOrigins[frame] == .dataChannel
            if isHighRateHistoryFrame(frame, family: family,
                                      allowUnfamiliarHistoryWrapperRouting: allowUnfamiliar) {
                highRate.append(frame); continue
            }
            let unreadable = !rejectedHistoricalRecords([frame], family: family,
                                                        allowUnfamiliarHistoryWrapperRouting: allowUnfamiliar).isEmpty
            guard unreadable || reasons[index] != nil else {
                if isRecord { records += 1 }
                continue
            }
            setAside.append(frame)
            if unreadable { rejected.append(frame) }
            // A layout nobody can read has no time to find either. The layout is the reason.
            let reason = reasons[index] ?? .unknownType
            leftOut.add(unreadable && reason == .noTime ? .unknownType : reason, 1)
        }
        self.clock = clock
        self.originals = came
        self.frames = frames
        self.parsed = parsed
        self.decoded = decoded
        self.setAside = setAside
        self.rejected = rejected
        self.leftOut = leftOut
        self.highRateFrames = highRate
        self.records = records
        self.layouts = layouts
        self.firstLayout = firstLayout
    }

    /// Replay has no END and cannot issue a grant. Retain the count interface for the import route.
    public func keep(in store: BackfillStoreWriting, archive: RawHistoryArchive, deviceId: String,
                     family: DeviceFamily) async throws -> [String: Int] {
        let receipt = try await keep(in: store, archive: archive, deviceId: deviceId, family: family,
                                     generation: 0, attempt: UUID(), sequence: 1)
        return receipt.rows
    }

    public func keep(in store: BackfillStoreWriting, archive: RawHistoryArchive, deviceId: String,
                     family: DeviceFamily, generation: Int, attempt: UUID, sequence: Int) async throws -> HistoryBlockReceipt {
        let new = try await store.insert(decoded, deviceId: deviceId, clock: .strapClockRaw)
        // Match live classification. Decoded records already have rows, and putting them
        // in the undated archive would make replay count them as missing a date.
        try archive.keep(setAside, trim: 0, family: family, clock: clock)
        let high = originals.filter { isHighRateHistoryFrame($0, family: family) }
        try archive.keepHighRate(high, trim: 0, clock: clock)
        return try await HistoryBlockReceipt.persist(store: store, source: deviceId, frames: originals,
            rows: Self.rowCounts(new), generation: generation, attempt: attempt, sequence: sequence, end: [])
    }

    /// How many rows it read, by kind. A kind without rows has no key.
    public var readRows: [String: Int] {
        let all: [String: Int] = [
            "hr": decoded.hr.count, "rr": decoded.rr.count, "events": decoded.events.count,
            "battery": decoded.battery.count, "spo2": decoded.spo2.count, "skinTemp": decoded.skinTemp.count,
            "resp": decoded.resp.count, "gravity": decoded.gravity.count, "steps": decoded.steps.count,
            "sleepState": decoded.sleepState.count, "ppgHr": decoded.ppgHr.count,
            "ppgWaveform": decoded.ppgWaveform.count, "ecgWaveform": decoded.ecgWaveform.count,
            "v18Aux": decoded.v18Aux.count,
        ]
        return all.filter { $0.value > 0 }
    }

    /// The first and the last second it has a heart rate, a beat or a movement for.
    public var span: ClosedRange<Int>? {
        let seconds = decoded.hr.map(\.ts) + decoded.gravity.map(\.ts) + decoded.rr.map(\.ts)
        guard let first = seconds.min(), let last = seconds.max() else { return nil }
        return first...last
    }

    /// What the store says was new, by the names of `readRows`.
    static func rowCounts(_ new: (hr: Int, rr: Int, events: Int, battery: Int,
                                  spo2: Int, skinTemp: Int, resp: Int, gravity: Int)) -> [String: Int] {
        let all: [String: Int] = [
            "hr": new.hr, "rr": new.rr, "events": new.events, "battery": new.battery, "spo2": new.spo2,
            "skinTemp": new.skinTemp, "resp": new.resp, "gravity": new.gravity,
        ]
        return all.filter { $0.value > 0 }
    }
}
