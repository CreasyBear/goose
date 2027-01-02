import Foundation
import WhoopProtocol
import WhoopStore

/// GATT notification channel provenance of an inbound strap frame.
/// Wire integer codes are shared verbatim with Android JNI (`SwiftCore.strapSyncFrameWithOrigin`).
public enum StrapFrameOrigin: Int32, Equatable, Hashable, Sendable {
    /// Fail-closed default for callers without GATT characteristic provenance.
    case unknown = 0
    /// `61080005` (WHOOP 4) / `fd4b0005` (WHOOP 5/MG) `DATA_FROM_STRAP`.
    case dataChannel = 1
    /// `61080004` (WHOOP 4) / `fd4b0004` (WHOOP 5/MG) `EVENTS_FROM_STRAP`.
    case eventChannel = 2
    /// `61080003` (WHOOP 4) / `fd4b0003` (WHOOP 5/MG) `CMD_FROM_STRAP`.
    case commandChannel = 3
    /// `fd4b0007` (WHOOP 5/MG auxiliary channel).
    case auxChannel = 4
}

/// When the strap may be told that a block arrived, once everything that came of it is stored. By the answer the strap may free
/// the whole block. While it gets none it never goes past the block: it repeats the END a few times, stops, and begins with the
/// same block at the next request.
///
/// **A block is told ONLY when verified complete:**
///
/// 1. Every meaningful declared count (`said > 0`) matches the intact verified frames received (`nonEventWhole + verifiedEventWhole`,
///    catching BOTH short counts and excess frames from the very first block, with no warm-up trust loophole or decay). Type-48
///    `EVENT` frames count toward `verifiedActual` ONLY when proven historical on `.dataChannel` (`DATA_FROM_STRAP`), without a
///    cross-channel `.eventChannel` duplicate, and bounded against `newestRecordTime` (either `<= newestRecordTime`, or within
///    `+60s` of `newestRecordTime` when `endUnix >= eventTime + 60s`). Unverified or ambiguous events earn 0 credit in
///    `verifiedActual` while still counting in `actualAll`.
/// 2. Zero frames in the block failed their integrity check (`broken.isEmpty`).
/// 3. Zero unresolved lost or stray bytes occurred (`lost == .nothing`, or `lost == .inTheBlock` only when every declared frame
///    arrived intact with zero events that could mask a lost record).
/// 4. Any persisted unresolved hold (`strap_asked_*`) is cleared ONLY AFTER a verified complete replay of that exact unresolved
///    block (matching 8-byte END token, declared count, observed anchor records, and minimum expected intact frames — allowing
///    hardware-refreshed `endUnix` on resend of the same held block) OR a changed block cut carrying positive proof of
///    equivalent/superset coverage (covering all observed anchor records and at least the unresolved declared/expected frame
///    count), and ONLY after durable receipt + trim cursor writes succeed (`clearHold()`).
///
/// **Otherwise the block is held, and all later blocks in the sync are held behind it.** Repeated incomplete or damaged copies
/// NEVER fall through to acknowledgement (`held == nil` always implies `neverCame == 0`). When retries stop bringing new intact
/// records or hit the retry limit, the verdict sets `stopSync = true` so the sync stops cleanly until a verified complete replay
/// of the same block arrives with durable receipts.
///
/// The retry notes stand in the store, as rows of the table for cursors, so they outlast the app. When one cannot be read or
/// written this throws, and the block has to be held like any other that the store could not take.
struct StrapFrameCount: Sendable {
    let store: BackfillStoreWriting
    let deviceId: String

    /// What the phone saw go wrong on the way.
    enum Lost: Equatable, Sendable {
        case nothing
        /// Bytes came between the frames of this block and became none.
        case inTheBlock
        /// Something is missing, and nobody can say of which block it is.
        case somewhere
    }

    /// Versioned durable proof binding an immediate WHOOP 5 clock-changed empty END hold to its exact
    /// prior contiguous, completely verified, host-submitted durable receipt `A`.
    /// Any missing field, schema mismatch, torn write, newer receipt, or failed range/ring continuity check
    /// degrades fail-closed to an ordinary persistent hold.
    struct CoveredHoldCandidate: Codable, Equatable, Sendable {
        static let currentVersion = 1

        /// Unresolved successor block `B` observed incomplete/damaged while `A`'s covered candidate was active
        /// (Blocker 1). Persisted atomically with the hold so a weakened `61/61` retry or disjoint `C` can
        /// NEVER skip `B`'s missing frame; clearing `A` requires also satisfying this obligation.
        struct SuccessorObligation: Codable, Equatable, Sendable {
            let endHex: String
            let endHash: UInt32
            let trimPage: UInt32
            let declaredCount: Int?
            let minExpectedFrames: Int
            let recordMarks: [Int]
            let brokenMarks: [Int]
        }

        let version: Int
        let source: String
        let family: String
        let attemptId: String
        let receiptRevision: Int
        let receiptSequence: Int
        let receiptDigest: String
        let endHex: String
        let trimPage: UInt32
        let declaredCount: Int
        let heldEndHash: UInt32
        let heldEndUnix: UInt32
        let heldEndSubsec: UInt16
        let priorEndUnix: UInt32
        let priorEndSubsec: UInt16
        let hostSubmitted: Bool
        /// Mandatory non-optional fresh correlated ring range observed during Attempt 1 (Blocker 2).
        let priorRangeRead: UInt32
        let priorRangeWrite: UInt32
        let priorRangeCapacity: UInt32
        /// Host wall unix seconds captured when this candidate hold was created (Blocker 2 single-lap ceiling).
        let createdAtUnix: Int
        /// Active unresolved obligation for an incomplete/damaged successor `B` observed while `A` was held (Blocker 1).
        var successorObligation: SuccessorObligation?

        /// Conservative single-lap ceiling in seconds: strictly below the minimum time to lap a ring of
        /// `capacity` pages at 1 page/sec AND hard-capped at 72 hours (259,200s).
        /// For WHOOP 5/MG (`capacity = 131,072`): 131,072s (~36.4h), comfortably above real-device retry gaps
        /// (~3.1h) while rejecting any multi-day full-ring lap or smaller-ring wrap alias.
        static func maxSingleLapSeconds(capacity: UInt32) -> UInt64 {
            min(UInt64(capacity), 259_200)
        }

        private func hasConsistentBaseFields(
            deviceId: String,
            askedEndHash: UInt32,
            askedEndBytes: [UInt8]?,
            askedDeclared: Int?
        ) -> Bool {
            guard version == Self.currentVersion,
                  !source.isEmpty, source == deviceId,
                  family == DeviceFamily.whoop5.rawValue,
                  UUID(uuidString: attemptId) != nil,
                  receiptRevision > 0, receiptSequence > 0,
                  receiptDigest.count == 64,
                  endHex.count == 16,
                  let askedEndBytes, askedEndBytes.count == 8,
                  askedEndBytes.hexLower == endHex,
                  heldEndHash == askedEndHash,
                  declaredCount > 0, askedDeclared == declaredCount,
                  trimPage < UInt32.max,
                  StrapFrameCount.trimCursor(in: askedEndBytes) == trimPage,
                  StrapFrameCount.validClock(heldEndUnix) != nil,
                  StrapFrameCount.validClock(priorEndUnix) != nil,
                  StrapFrameCount.validSubsec(heldEndSubsec) != nil,
                  StrapFrameCount.validSubsec(priorEndSubsec) != nil,
                  (heldEndUnix != priorEndUnix || heldEndSubsec != priorEndSubsec),
                  hostSubmitted,
                  createdAtUnix > 0,
                  let prior = ExternalTrimRange(readPointer: priorRangeRead, writePointer: priorRangeWrite, capacity: priorRangeCapacity),
                  trimPage < prior.capacity,
                  prior.backlog < prior.capacity else {
                return false
            }
            if let ob = successorObligation {
                guard ob.endHex.count == 16,
                      ob.trimPage < prior.capacity,
                      ob.minExpectedFrames >= 0,
                      ob.declaredCount.map({ $0 > 0 }) ?? true else {
                    return false
                }
            }
            return true
        }

        func isWellFormedForCreation(
            deviceId: String,
            askedEndHash: UInt32,
            askedEndBytes: [UInt8]?,
            askedDeclared: Int?,
            currentAttemptId: String
        ) -> Bool {
            attemptId == currentAttemptId
                && successorObligation == nil
                && hasConsistentBaseFields(
                    deviceId: deviceId,
                    askedEndHash: askedEndHash,
                    askedEndBytes: askedEndBytes,
                    askedDeclared: askedDeclared
                )
        }

        func isWellFormedForClearance(
            deviceId: String,
            askedEndHash: UInt32,
            askedEndBytes: [UInt8]?,
            askedDeclared: Int?,
            currentAttemptId: String
        ) -> Bool {
            !currentAttemptId.isEmpty
                && attemptId != currentAttemptId
                && hasConsistentBaseFields(
                    deviceId: deviceId,
                    askedEndHash: askedEndHash,
                    askedEndBytes: askedEndBytes,
                    askedDeclared: askedDeclared
                )
        }

        /// Proves that `freshRange` has trim pinned at this exact covered boundary `trimPage`,
        /// non-empty half-ring-bounded active backlog (`0 < active < capacity / 2`), strict non-wrapping
        /// forward progression from mandatory `priorRange` (same `capacity`), valid non-sentinel `incomingEndUnix`
        /// and `incomingEndSubsec` (Blocker 3), and both strap clock and host wall clock elapsed times strictly
        /// inside the single-lap ceiling (`maxSingleLapSeconds(capacity:)` — Blocker 2).
        func provesContinuousCoveredAdvance(
            freshRange: ExternalTrimRange,
            incomingTrim: UInt32,
            incomingEndUnix: UInt32?,
            incomingEndSubsec: UInt16?,
            nowUnix: Int
        ) -> Bool {
            guard let prior = ExternalTrimRange(readPointer: priorRangeRead, writePointer: priorRangeWrite, capacity: priorRangeCapacity),
                  prior.capacity == freshRange.capacity else {
                return false
            }
            let active = freshRange.backlog
            guard active > 0, active < freshRange.capacity / 2 else { return false }
            guard trimPage < freshRange.capacity, incomingTrim < freshRange.capacity else { return false }
            guard freshRange.readPointer == trimPage else { return false }
            let incomingDist = ExternalTrimRange.circularDistance(
                from: freshRange.readPointer,
                to: incomingTrim,
                capacity: freshRange.capacity
            )
            guard incomingDist > 0, incomingDist <= active else { return false }
            let aDist = ExternalTrimRange.circularDistance(
                from: prior.readPointer,
                to: trimPage,
                capacity: prior.capacity
            )
            let priorWDist = ExternalTrimRange.circularDistance(
                from: prior.readPointer,
                to: prior.writePointer,
                capacity: prior.capacity
            )
            let freshWDist = ExternalTrimRange.circularDistance(
                from: prior.readPointer,
                to: freshRange.writePointer,
                capacity: freshRange.capacity
            )
            // Require strict forward non-wrapping progression from priorRead through A.page to fresh writePointer.
            guard aDist + active < freshRange.capacity,
                  freshWDist == aDist + active,
                  freshWDist >= priorWDist else {
                return false
            }
            // Blocker 3: validate B's full END clock pair (unix AND subsec, rejecting 0xFFFF sentinel).
            guard let incomingEndUnix, StrapFrameCount.validClock(incomingEndUnix) != nil,
                  let incomingEndSubsec, StrapFrameCount.validSubsec(incomingEndSubsec) != nil else {
                return false
            }
            // Blocker 2: bounded forward strap and host elapsed time within conservative single-lap ceiling.
            let maxLap = Self.maxSingleLapSeconds(capacity: freshRange.capacity)
            guard incomingEndUnix >= priorEndUnix,
                  incomingEndUnix >= heldEndUnix,
                  UInt64(incomingEndUnix - priorEndUnix) <= maxLap else {
                return false
            }
            guard createdAtUnix > 0,
                  nowUnix >= createdAtUnix,
                  UInt64(nowUnix - createdAtUnix) <= maxLap else {
                return false
            }
            return true
        }

        /// Blocker 1: when an earlier incomplete/damaged successor `B` was observed while `A` was held,
        /// any clean incoming block clearing `A` MUST also satisfy `B`'s persisted obligation via exact
        /// verified replay or proven superset anchor coverage.
        func satisfiesSuccessorObligation(
            endHex incomingEndHex: String,
            said: Int?,
            verifiedActual: Int,
            records: Set<Int>
        ) -> Bool {
            guard let ob = successorObligation else { return true }
            let obRecords = Set(ob.recordMarks)
            let sameObEnd = incomingEndHex == ob.endHex
            let sameObDeclared = ob.declaredCount == said
            let coversObRecords = obRecords.isSubset(of: records)
            let meetsObMinFrames = verifiedActual >= ob.minExpectedFrames
            let satisfiesSame = sameObEnd && sameObDeclared && coversObRecords && meetsObMinFrames
            let satisfiesSuperset = !sameObEnd
                && !obRecords.isEmpty
                && coversObRecords
                && meetsObMinFrames
                && (ob.declaredCount == nil || (said != nil && said! >= ob.declaredCount!))
            return satisfiesSame || satisfiesSuperset
        }
    }

    struct Block: Sendable {
        /// What came since the strap last said START or END. A frame that came twice is one.
        let frames: Set<[UInt8]>
        /// How many more the caller has put somewhere else; nil when it does not say.
        let elsewhere: Int?
        /// The number in the END (`said`).
        let said: Int?
        let lost: Lost
        /// What failed its check since the last END.
        let broken: Set<[UInt8]>
        /// The eight bytes of the END.
        let end: [UInt8]
        /// The END's own unix timestamp, when present on the wire.
        let endUnix: UInt32?
        /// The END's own subsecond word, when present on the wire (0xFFFF is an invalid sentinel — Blocker 3).
        let endSubsec: UInt16?
        let family: DeviceFamily
        /// Per-frame GATT notification channel provenance for `frames` (defaults to `.unknown`).
        let frameOrigins: [[UInt8]: StrapFrameOrigin]
        /// Normalized type-48 event keys seen on `.eventChannel` (`04`) during this piece.
        let liveChannelEventKeys: Set<[UInt8]>
        /// Wrap-safe circular ring range reported by a correlated, successful `GET_DATA_RANGE` reply;
        /// used only to clear an obsolete persisted hold when the strap itself externally trimmed past `before.trimCursor`.
        let externalRange: ExternalTrimRange?
        /// Strictly fresh correlated `GET_DATA_RANGE` reply obtained for THIS sync attempt (never a link cache).
        /// Required for covered-candidate hold clearance.
        let freshExternalRange: ExternalTrimRange?
        /// Current sync attempt identifier (prevents same-attempt candidate clearance).
        let attemptId: UUID
        /// True only for the very first block (`sequence == 1`, `contiguous == 0`) of a fresh sync attempt.
        let isFirstBlockOfSync: Bool
        /// Current host wall unix seconds for single-lap ceiling validation (Blocker 2).
        let nowUnix: Int
        /// Non-nil ONLY when `Backfiller` proved every precondition for an immediate WHOOP 5 clock-only
        /// empty END following a host-submitted durable receipt `A`.
        let coveredProposal: CoveredHoldCandidate?

        init(frames: Set<[UInt8]>, elsewhere: Int?, said: Int?, lost: Lost,
             broken: Set<[UInt8]>, end: [UInt8], endUnix: UInt32?, endSubsec: UInt16? = nil, family: DeviceFamily,
             frameOrigins: [[UInt8]: StrapFrameOrigin] = [:],
             liveChannelEventKeys: Set<[UInt8]> = [],
             externalRange: ExternalTrimRange? = nil,
             freshExternalRange: ExternalTrimRange? = nil,
             attemptId: UUID = UUID(),
             isFirstBlockOfSync: Bool = false,
             nowUnix: Int = Int(Date().timeIntervalSince1970),
             coveredProposal: CoveredHoldCandidate? = nil) {
            self.frames = frames
            self.elsewhere = elsewhere
            self.said = said
            self.lost = lost
            self.broken = broken
            self.end = end
            self.endUnix = endUnix
            self.endSubsec = endSubsec
            self.family = family
            self.frameOrigins = frameOrigins
            self.liveChannelEventKeys = liveChannelEventKeys
            self.externalRange = externalRange
            self.freshExternalRange = freshExternalRange
            self.attemptId = attemptId
            self.isFirstBlockOfSync = isFirstBlockOfSync
            self.nowUnix = nowUnix
            self.coveredProposal = coveredProposal
        }
    }

    struct Verdict: Sendable {
        /// Why the block has to be held, and nil when the strap may be told.
        let held: HistoryHeldReason?
        /// How many frames its END says did not arrive intact. Always 0 when `held == nil`.
        var neverCame = 0
        /// True when repeated loss or damage reached the retry cap and the sync should stop until a verified complete replay.
        var stopSync = false
        /// True when a prior persisted unresolved hold has been satisfied and must be cleared ONLY after durable receipt + cursor writes succeed.
        var clearHold = false
        /// True when `clearHold` was authorized via covered-candidate successor recovery (requires host raw durability before commit).
        var clearHoldViaCandidate = false
        /// Expected prior receipt + candidate JSON check verified atomically inside Transaction 2 when clearing a covered candidate.
        var expectedPriorReceiptForCommit: ExpectedPriorReceiptCheck? = nil
        /// Intact verified record marks and verified actual count computed for this block (used by Phase 2 re-validation).
        var verifiedRecordMarks: Set<Int> = []
        var verifiedActualCount: Int = 0
        /// Redacted candidate evaluation flags for diagnostics.
        var evaluatedCandidateHold = false
        var candidateReceiptMatched = false
        var candidateHostSubmitted = false
        var candidateRangeEligible = false
        /// For the strap log. Counts only.
        var lines: [String] = []
    }

    /// The block that is being asked for.
    private struct Asked {
        var end: UInt32
        /// Exact 8-byte END token of the unresolved block (nil only for legacy rows persisted before this field existed).
        var endBytes: [UInt8]?
        /// END unix timestamp of the unresolved block.
        var endUnix: UInt32?
        /// Declared wire frame count (`said > 0`) of the unresolved block; nil if the END declared none (`0`).
        var declaredCount: Int?
        /// Minimum intact non-event frames required to prove completeness of the unresolved block.
        var minExpectedFrames: Int
        /// The marks of what came of it (`mark`), and of what came since the latest cut. All of it is stored.
        var came: Set<Int> = [], underEnd: Set<Int> = []
        /// How many rows hold `came`, and where those of `underEnd` begin.
        var rows = 0, from = 0
        /// How many copies brought a record that had not come before, and how many in a row brought none since.
        var fruitful = 0, idle = 0
        var signs: Signs = []

        var records: Set<Int> { came.filter { $0 & StrapFrameCount.brokenBit == 0 } }
        var broken: Set<Int> { came.filter { $0 & StrapFrameCount.brokenBit != 0 } }
        var trimCursor: UInt32? { endBytes.flatMap(StrapFrameCount.trimCursor(in:)) }
    }

    private struct Signs: OptionSet {
        let rawValue: Int
        static let number = Signs(rawValue: 1), bytesInTheBlock = Signs(rawValue: 2), bytesSomewhere = Signs(rawValue: 4)
        static let damage = Signs(rawValue: 8)
    }

    private static let idleCopies = 3, fruitfulCopies = 100
    private static let brokenBit = 1 << 32
    private static let hasEndUnixFlag: UInt64 = 1 << 6
    private static let hasMetaFlag: UInt64 = 1 << 7

    private var askedName: String { "strap_asked_block:\(deviceId)" }
    private var askedCutName: String { "strap_asked_cut:\(deviceId)" }
    private var askedEndName: String { "strap_asked_end:\(deviceId)" }
    private var askedDeclName: String { "strap_asked_decl:\(deviceId)" }
    private var askedMinName: String { "strap_asked_min:\(deviceId)" }
    var coveredCandidateName: String { "strap_asked_covered_candidate.v1:\(deviceId)" }
    var clearHoldCursorNames: [String] { [askedName, askedCutName, askedEndName, askedDeclName, askedMinName] }
    private func cameName(_ place: Int) -> String { "strap_asked_came:\(deviceId):\(place)" }

    /// The number in a verified HISTORY_END, and nil when it has none: at byte 13 on WHOOP 4 and at byte 17 on WHOOP 5.
    static func said(in end: [UInt8], family: DeviceFamily) -> Int? {
        let start = family == .whoop5 ? 17 : 13
        guard end.count - 4 >= start + 4 else { return nil }
        let number = (0..<4).reduce(0) { $0 | Int(end[start + $1]) << (8 * $1) }
        return number > 0 ? number : nil
    }

    /// Whether `frame` says that it is a record from the strap's memory. The strap sends the same bytes each time. An event or a
    /// line of text can be of this moment.
    static func isRecord(_ frame: [UInt8], family: DeviceFamily) -> Bool {
        let kind = family == .whoop5 ? 8 : 4
        return frame.count > kind && (frame[kind] == 47 || frame[kind] == 52)
    }

    static func isEvent(_ frame: [UInt8], family: DeviceFamily) -> Bool {
        let kind = family == .whoop5 ? 8 : 4
        return frame.count > kind && frame[kind] == 48
    }

    /// Normalized identity key for a type-48 `EVENT` frame, excluding outer framing header, sequence byte,
    /// and trailing CRC32 so identical events arriving on `EVENT_04` and `DATA_05` match even if their outer
    /// per-channel sequence numbers differ.
    static func eventKey(of frame: [UInt8], family: DeviceFamily) -> [UInt8] {
        let payloadStart = family == .whoop5 ? 10 : 6
        guard frame.count >= payloadStart + 4 else { return frame }
        return Array(frame[payloadStart..<(frame.count - 4)])
    }

    /// Whether a raw strap u32 unix clock word is valid (rejects both 0 and the 0xFFFF_FFFF sentinel).
    static func validClock(_ raw: UInt32) -> UInt32? {
        raw > 0 && raw < UInt32.max ? raw : nil
    }

    /// Whether a raw strap u16 subsecond word is valid (rejects the 0xFFFF sentinel).
    static func validSubsec(_ raw: UInt16) -> UInt16? {
        raw < UInt16.max ? raw : nil
    }

    /// Extract the little-endian u32 trim cursor from an 8-byte `HISTORY_END` token, rejecting the
    /// `0xFFFF_FFFF` no-cursor sentinel.
    static func trimCursor(in endBytes: [UInt8]) -> UInt32? {
        guard endBytes.count >= 4 else { return nil }
        let raw = UInt32(endBytes[0])
            | (UInt32(endBytes[1]) << 8)
            | (UInt32(endBytes[2]) << 16)
            | (UInt32(endBytes[3]) << 24)
        return raw < UInt32.max ? raw : nil
    }

    /// Raw u32 unix timestamp word inside a verified type-48 `EVENT` frame, or nil when absent/unverified.
    static func rawEventTime(in frame: [UInt8], family: DeviceFamily,
                             allowUnfamiliarHistoryWrapperRouting: Bool = false) -> UInt32? {
        guard isEvent(frame, family: family),
              verifyFrame(frame, family: family,
                          allowUnfamiliarHistoryWrapperRouting: allowUnfamiliarHistoryWrapperRouting).ok else {
            return nil
        }
        let start = family == .whoop5 ? 12 : 8
        guard frame.count - 4 >= start + 4 else { return nil }
        return UInt32(frame[start])
            | (UInt32(frame[start + 1]) << 8)
            | (UInt32(frame[start + 2]) << 16)
            | (UInt32(frame[start + 3]) << 24)
    }

    /// The strap's own unix timestamp inside a verified type-48 `EVENT` frame: u32 LE at offset 8 on WHOOP 4
    /// and offset 12 on WHOOP 5/MG (bounded before the 4-byte CRC32 trailer). Returns nil if absent, 0, or UInt32.max.
    static func eventTime(in frame: [UInt8], family: DeviceFamily,
                          allowUnfamiliarHistoryWrapperRouting: Bool = false) -> UInt32? {
        rawEventTime(in: frame, family: family,
                     allowUnfamiliarHistoryWrapperRouting: allowUnfamiliarHistoryWrapperRouting)
            .flatMap(validClock)
    }

    /// The strap's own unix timestamp inside an intact historical record (`type 47` or decoded WHOOP 5 `type 52` IMU).
    /// Rejects both 0 and UInt32.max (0xFFFF_FFFF) as invalid clock sentinels.
    static func recordTime(in frame: [UInt8], family: DeviceFamily,
                           allowUnfamiliarHistoryWrapperRouting: Bool = false) -> UInt32? {
        guard isRecord(frame, family: family) else { return nil }
        let parsed = parseFrame(frame, family: family,
                                allowUnfamiliarHistoryWrapperRouting: allowUnfamiliarHistoryWrapperRouting)
        if parsed.ok, parsed.typeName == "HISTORICAL_DATA",
           let ts = parsed.parsed["unix"]?.intValue,
           let u32 = UInt32(exactly: ts) {
            return validClock(u32)
        }
        if family == .whoop5, frame.count > 8, frame[8] == 52,
           verifyFrame(frame, family: .whoop5,
                       allowUnfamiliarHistoryWrapperRouting: allowUnfamiliarHistoryWrapperRouting).ok,
           let baseTs = Whoop5RawImu.decode(frame)?.baseTs,
           let u32 = UInt32(exactly: baseTs) {
            return validClock(u32)
        }
        return nil
    }

    /// The events among `frames` that happened while the block was on its way. An event of the block itself stands beside its
    /// records in the strap's memory, so it is about as old as they are. All of these times are the strap's own, so it does not
    /// matter whether its clock is right.
    static func liveEvents(among frames: [[UInt8]], _ parsed: [ParsedFrame]) -> Set<[UInt8]> {
        func sec(_ frame: ParsedFrame, _ type: String, _ key: String) -> UInt32? {
            guard frame.ok, frame.typeName == type,
                  let raw = frame.parsed[key]?.intValue,
                  let u32 = UInt32(exactly: raw) else { return nil }
            return validClock(u32)
        }
        guard let newest = parsed.lazy.compactMap({ sec($0, "HISTORICAL_DATA", "unix") }).max() else { return [] }
        return Set(zip(frames, parsed).filter { sec($0.1, "EVENT", "event_timestamp").map { UInt64($0) > UInt64(newest) + 3_600 } ?? false }.map(\.0))
    }

    func check(_ block: Block) async throws -> Verdict {
        var lines: [String] = []
        let before = try await lastAsked()
        let whole = block.frames.subtracting(block.broken)
        let nonEventWhole = whole.filter { !Self.isEvent($0, family: block.family) }
        let eventWhole = whole.filter { Self.isEvent($0, family: block.family) }
        let records = Set(nonEventWhole.filter {
            Self.isRecord($0, family: block.family)
                && verifyFrame($0, family: block.family,
                               allowUnfamiliarHistoryWrapperRouting: block.frameOrigins[$0] == .dataChannel).ok
        }.map { Self.mark(of: $0, isBroken: false) })
        let broken = Set(block.broken.map { Self.mark(of: $0, isBroken: true) })

        let nonDataEvents = eventWhole.filter { (block.frameOrigins[$0] ?? .unknown) != .dataChannel }
        let newestRecordTime: UInt32? = nonDataEvents.isEmpty ? nil : nonEventWhole
            .compactMap {
                Self.recordTime(in: $0, family: block.family,
                                allowUnfamiliarHistoryWrapperRouting: block.frameOrigins[$0] == .dataChannel)
            }
            .max()

        // When the END carries a sentinel clock (0 or UInt32.max), reject DATA_05 type-48 event
        // deficit credit (counted in actualAll as unverified -> holds `.frameMissed`, 0 ACKs).
        let endUnixIsSentinel = block.endUnix.map { Self.validClock($0) == nil } ?? false
        var verifiedEventWhole: Set<[UInt8]> = []
        var ambiguousEventWhole: Set<[UInt8]> = []
        for event in eventWhole {
            let origin = block.frameOrigins[event] ?? .unknown
            if origin == .dataChannel {
                // Proven DATA_05 intact type-48 event: credit 1:1 regardless of record presence,
                // off-wrist charging gap, or live EVENT_04 mirror, rejecting sentinel clocks
                // (`endUnix == 0 || endUnix == UInt32.max` or `eventTime == UInt32.max`).
                let rawTs = Self.rawEventTime(in: event, family: block.family,
                                              allowUnfamiliarHistoryWrapperRouting: true)
                if !endUnixIsSentinel && rawTs != UInt32.max {
                    verifiedEventWhole.insert(event)
                } else {
                    ambiguousEventWhole.insert(event)
                }
                continue
            }
            // Non-DATA_05 origins (.unknown, .commandChannel, .auxChannel, or stray .eventChannel):
            // Preserve the > newestRecordTime + 3600s live-outlier exclusion and fail closed with 0 credit
            // in verifiedActual while still contributing to actualAll.
            let evTime = Self.eventTime(in: event, family: block.family)
            if let newest = newestRecordTime, let evTime, UInt64(evTime) > UInt64(newest) + 3_600 {
                continue
            }
            ambiguousEventWhole.insert(event)
        }

        // Every meaningful declared count is enforced starting from the very first block (no warm-up trust
        // loophole, no decay), catching both short counts and excess frames. Proven DATA_05 intact type-48
        // events count 1:1 toward `verifiedActual`; unverified non-DATA_05 events earn 0 credit while still
        // contributing to `actualAll` (catching both deficit substitution and excess frames).
        var lacking = 0
        var excess = 0
        var uncountedDeclared = false
        var hasAll = false
        var ambiguousEventDeficit = false
        var verifiedActual = nonEventWhole.count + verifiedEventWhole.count
        if let said = block.said {
            if let elsewhere = block.elsewhere, elsewhere >= 0 {
                verifiedActual = nonEventWhole.count + verifiedEventWhole.count + elsewhere
                let actualAll = nonEventWhole.count + verifiedEventWhole.count + ambiguousEventWhole.count + elsewhere
                if verifiedActual < said {
                    lacking = said - verifiedActual
                    ambiguousEventDeficit = !ambiguousEventWhole.isEmpty
                } else if actualAll > said {
                    excess = actualAll - said
                } else {
                    // Stray bytes within the block are resolved only when all declared frames arrived intact
                    // with zero damaged frames and zero unverified/ambiguous events.
                    hasAll = block.broken.isEmpty && ambiguousEventWhole.isEmpty
                }
            } else {
                uncountedDeclared = true
            }
        } else if let elsewhere = block.elsewhere, elsewhere >= 0 {
            verifiedActual = nonEventWhole.count + verifiedEventWhole.count + elsewhere
        }

        var signs: Signs = []
        if lacking > 0 || excess > 0 || uncountedDeclared { signs.insert(.number) }
        let stray: Signs = block.lost == .somewhere ? .bytesSomewhere
            : (block.lost == .inTheBlock && !hasAll ? .bytesInTheBlock : [])
        if !stray.isEmpty { signs.insert(stray) }
        if !block.broken.isEmpty { signs.insert(.damage) }

        // A persisted unresolved hold (`before`) is NEVER cleared by an unverified disjoint later END or
        // a weakened declaration on the same trim token. It clears ONLY when this block is locally clean AND:
        //  (1) replays the exact same unresolved block (matching 8-byte trim token and declared count,
        //      allowing hardware-refreshed `endUnix` on resend — including recordless event/console blocks
        //      where `before.records.isEmpty`) with verified complete coverage, OR
        //  (2) is a different-token cut with positive proof of equivalent/superset coverage over all
        //      observed anchor records and at least the unresolved declared/expected frame count, OR
        //  (3) carries explicit wrap-safe `GET_DATA_RANGE` ring proof (`ExternalTrimRange.provesExternallyTrimmed`)
        //      showing the held cursor sits strictly outside the strap's active backlog `[readPointer, writePointer)`
        //      while the incoming trim sits inside it, and this incoming block is 100% locally clean (`broken.isEmpty`,
        //      `lost == .nothing`), OR
        //  (4) is a fresh-sync first block on WHOOP 5/MG with 100% locally verified positive count, full 8-byte token,
        //      valid non-sentinel clock, fresh correlated `GET_DATA_RANGE` pinning `readPointer == candidate.trimPage`
        //      with continuous non-wrapping ring geometry and strictly forward `incomingTrim` in `(trimPage, writePointer]`,
        //      matching a versioned persisted `CoveredHoldCandidate` bound to the immutable latest durable receipt `A`
        //      with confirmed host submission.
        var blocksUnresolvedHold = false
        var clearHoldViaCandidate = false
        var expectedPriorReceiptForCommit: ExpectedPriorReceiptCheck? = nil
        var evaluatedCandidateHold = false
        var candidateReceiptMatched = false
        var candidateHostSubmitted = false
        var candidateRangeEligible = false
        let existingCandidateEntry: (raw: String, candidate: CoveredHoldCandidate)?
        if let before, before.records.isEmpty, before.broken.isEmpty {
            existingCandidateEntry = try await loadCoveredCandidateWithRaw()
        } else {
            existingCandidateEntry = nil
        }
        if let before {
            let sameEndBytes = before.endBytes.map { $0 == block.end } ?? (before.end == crc32(block.end))
            let sameDeclared = before.declaredCount == block.said
            let isSameUnresolvedBlock = sameEndBytes && sameDeclared

            if signs.isEmpty {
                let coversObservedRecords = before.records.isSubset(of: records)
                let meetsMinFrames = verifiedActual >= before.minExpectedFrames
                let satisfiesSameBlock = isSameUnresolvedBlock && coversObservedRecords && meetsMinFrames
                let satisfiesSupersetCut = !sameEndBytes
                    && !before.records.isEmpty
                    && coversObservedRecords
                    && meetsMinFrames
                    && (before.declaredCount == nil || (block.said != nil && block.said! >= before.declaredCount!))
                let satisfiesExternalTrimAdvance: Bool
                if !sameEndBytes,
                   block.broken.isEmpty,
                   block.lost == .nothing,
                   let heldTrim = before.trimCursor,
                   let range = block.externalRange,
                   let incomingTrim = Self.trimCursor(in: block.end),
                   range.provesExternallyTrimmed(heldTrim: heldTrim, incomingTrim: incomingTrim),
                   // Blocker 1: never externally bypass an active unresolved successor obligation still inside the active ring.
                   (existingCandidateEntry?.candidate.successorObligation.map {
                       range.provesExternallyTrimmed(heldTrim: $0.trimPage, incomingTrim: incomingTrim)
                   } ?? true) {
                    satisfiesExternalTrimAdvance = true
                    lines.append("Frames: prior unresolved block hold (trim=\(heldTrim)) is obsolete because strap range advanced to [read=\(range.readPointer), write=\(range.writePointer), cap=\(range.capacity)). Clearing stale hold and advancing to trim=\(incomingTrim) with a history gap.")
                } else {
                    satisfiesExternalTrimAdvance = false
                }
                var satisfiesCoveredCandidateAdvance = false
                if !(satisfiesSameBlock || satisfiesSupersetCut || satisfiesExternalTrimAdvance),
                   block.family == .whoop5,
                   before.records.isEmpty,
                   before.broken.isEmpty,
                   let (candidateRaw, candidate) = existingCandidateEntry {
                    evaluatedCandidateHold = true
                    let wellFormed = candidate.isWellFormedForClearance(
                        deviceId: deviceId,
                        askedEndHash: before.end,
                        askedEndBytes: before.endBytes,
                        askedDeclared: before.declaredCount,
                        currentAttemptId: block.attemptId.uuidString
                    )
                    candidateHostSubmitted = wellFormed && candidate.hostSubmitted
                    if wellFormed {
                        candidateReceiptMatched = try await store.verifyLatestHistoryReceipt(
                            source: deviceId,
                            revision: candidate.receiptRevision,
                            digest: candidate.receiptDigest,
                            endHex: candidate.endHex
                        )
                    }
                    let incomingClean = block.isFirstBlockOfSync
                        && !sameEndBytes
                        && block.broken.isEmpty
                        && block.lost == .nothing
                        && ambiguousEventWhole.isEmpty
                        && (block.elsewhere.map { $0 >= 0 } ?? false)
                        && (block.said.map { $0 > 0 && verifiedActual == $0 } ?? false)
                        && block.end.count == 8
                        && (block.endUnix.flatMap(Self.validClock) != nil)
                        && (block.endSubsec.flatMap(Self.validSubsec) != nil)
                    if wellFormed, incomingClean,
                       let incomingTrim = Self.trimCursor(in: block.end),
                       let freshRange = block.freshExternalRange,
                       candidate.provesContinuousCoveredAdvance(
                           freshRange: freshRange,
                           incomingTrim: incomingTrim,
                           incomingEndUnix: block.endUnix,
                           incomingEndSubsec: block.endSubsec,
                           nowUnix: block.nowUnix
                       ) {
                        candidateRangeEligible = true
                        let satisfiesObligation = candidate.satisfiesSuccessorObligation(
                            endHex: block.end.hexLower,
                            said: block.said,
                            verifiedActual: verifiedActual,
                            records: records
                        )
                        if candidateReceiptMatched && candidateHostSubmitted && satisfiesObligation {
                            satisfiesCoveredCandidateAdvance = true
                            clearHoldViaCandidate = true
                            expectedPriorReceiptForCommit = ExpectedPriorReceiptCheck(
                                revisionKey: HistoryBlockReceipt.revisionKey(for: deviceId),
                                revision: candidate.receiptRevision,
                                digest: candidate.receiptDigest,
                                endHex: candidate.endHex,
                                stateKey: coveredCandidateName,
                                expectedStateValue: candidateRaw
                            )
                            lines.append("Frames: prior covered clock-changed empty END candidate (trim=\(candidate.trimPage), rev=\(candidate.receiptRevision)) is satisfied by fresh range [read=\(freshRange.readPointer), write=\(freshRange.writePointer), cap=\(freshRange.capacity)) and verified successor (trim=\(incomingTrim)).")
                        }
                    }
                }
                if !(satisfiesSameBlock || satisfiesSupersetCut || satisfiesExternalTrimAdvance || satisfiesCoveredCandidateAdvance) {
                    blocksUnresolvedHold = true
                    signs.insert(.number)
                    let expected = max(before.declaredCount ?? 0, before.minExpectedFrames)
                    lacking = max(lacking, max(1, expected - before.records.count))
                }
            }
        }

        if !signs.isEmpty {
            let known = before?.records ?? []
            let sameEndBytes = before.map { $0.endBytes.map { $0 == block.end } ?? ($0.end == crc32(block.end)) } ?? true
            let sameDeclared = before.map { $0.declaredCount == block.said } ?? true
            let isSameUnresolvedBlock = before != nil && sameEndBytes && sameDeclared
            let isOverlappingCut = before != nil && !sameEndBytes &&
                (!before!.records.isDisjoint(with: records) || !before!.broken.isDisjoint(with: broken))
            let isRelatedAttempt = before == nil || isSameUnresolvedBlock || isOverlappingCut

            // Cap expected frame floor at `block.said` whenever the END carries a positive declaration so
            // extra damaged traffic (e.g. a CRC-failed EVENT_04 alongside 88 intact DATA_05 frames) still
            // holds as `frameBroken` and archives damage WITHOUT inflating `minExpectedFrames` above the
            // declared count and permanently wedging subsequent clean replays.
            let rawAttemptFrames = verifiedActual + block.broken.count
            let attemptExpected = block.said.map { min($0, rawAttemptFrames) } ?? rawAttemptFrames
            var asked: Asked
            let newMarks: Set<Int>
            let isFruitful: Bool
            var validatedCoveredCandidate: CoveredHoldCandidate?
            var updatedCandidateForPriorHold: CoveredHoldCandidate?
            if let existing = before {
                asked = existing
                asked.signs.formUnion(signs)
                if isRelatedAttempt && !blocksUnresolvedHold {
                    if !sameEndBytes { (asked.from, asked.underEnd) = (asked.rows, []) }
                    let updatedMin = max(asked.minExpectedFrames, block.said ?? 0, attemptExpected)
                    asked.minExpectedFrames = asked.declaredCount.map { min(updatedMin, $0) } ?? updatedMin
                    isFruitful = !records.isSubset(of: known)
                    newMarks = records.union(broken).subtracting(asked.came)
                } else {
                    // Disjoint later END or changed END on same trim token: preserve the original unresolved
                    // block identity, declaration, and anchor records intact.
                    // Blocker 1: when a covered candidate `A` is active and a fresh-attempt successor `B`
                    // arrives locally incomplete or damaged (`!blocksUnresolvedHold`), persist `B`'s
                    // unresolved obligation atomically on the candidate so a weakened `61/61` or disjoint `C`
                    // can NEVER skip `B`'s missing frame!
                    if !blocksUnresolvedHold,
                       !sameEndBytes,
                       block.end.count == 8,
                       let bTrim = Self.trimCursor(in: block.end),
                       let (_, activeCandidate) = existingCandidateEntry,
                       activeCandidate.isWellFormedForClearance(
                           deviceId: deviceId,
                           askedEndHash: existing.end,
                           askedEndBytes: existing.endBytes,
                           askedDeclared: existing.declaredCount,
                           currentAttemptId: block.attemptId.uuidString
                       ),
                       bTrim < activeCandidate.priorRangeCapacity {
                        var nextCandidate = activeCandidate
                        let incomingHex = block.end.hexLower
                        if let ob = activeCandidate.successorObligation {
                            let obRecords = Set(ob.recordMarks)
                            let obBroken = Set(ob.brokenMarks)
                            let matchesOb = incomingHex == ob.endHex && block.said == ob.declaredCount
                            let overlapsOb = incomingHex != ob.endHex
                                && (!obRecords.isDisjoint(with: records) || !obBroken.isDisjoint(with: broken))
                            if matchesOb || overlapsOb {
                                let mergedRecords = obRecords.union(records)
                                let mergedBroken = obBroken.union(broken)
                                let rawUpdatedMin = max(ob.minExpectedFrames, block.said ?? 0, attemptExpected)
                                let cappedMin = ob.declaredCount.map { min(rawUpdatedMin, $0) } ?? rawUpdatedMin
                                nextCandidate.successorObligation = CoveredHoldCandidate.SuccessorObligation(
                                    endHex: ob.endHex,
                                    endHash: ob.endHash,
                                    trimPage: ob.trimPage,
                                    declaredCount: ob.declaredCount,
                                    minExpectedFrames: cappedMin,
                                    recordMarks: mergedRecords.sorted(),
                                    brokenMarks: mergedBroken.sorted()
                                )
                                updatedCandidateForPriorHold = nextCandidate
                            }
                        } else {
                            nextCandidate.successorObligation = CoveredHoldCandidate.SuccessorObligation(
                                endHex: incomingHex,
                                endHash: crc32(block.end),
                                trimPage: bTrim,
                                declaredCount: block.said,
                                minExpectedFrames: block.said ?? attemptExpected,
                                recordMarks: records.sorted(),
                                brokenMarks: broken.sorted()
                            )
                            updatedCandidateForPriorHold = nextCandidate
                        }
                    }
                    isFruitful = false
                    newMarks = []
                }
            } else {
                asked = Asked(
                    end: crc32(block.end),
                    endBytes: block.end,
                    endUnix: block.endUnix,
                    declaredCount: block.said,
                    minExpectedFrames: block.said ?? attemptExpected
                )
                asked.signs = signs
                isFruitful = true
                newMarks = records.union(broken)

                // A new covered-candidate link is persisted ONLY when there is zero pre-existing hold,
                // zero frames/broken/loss in this piece, WHOOP 5, a well-formed proposal bound to this attempt
                // with mandatory Attempt-1 `priorRange`, and the latest durable source receipt still matches
                // (revision, digest, full 8-byte token).
                if block.family == .whoop5,
                   block.frames.isEmpty,
                   block.broken.isEmpty,
                   block.lost == .nothing,
                   block.elsewhere == 0,
                   records.isEmpty,
                   broken.isEmpty,
                   let proposal = block.coveredProposal,
                   proposal.isWellFormedForCreation(
                       deviceId: deviceId,
                       askedEndHash: asked.end,
                       askedEndBytes: asked.endBytes,
                       askedDeclared: asked.declaredCount,
                       currentAttemptId: block.attemptId.uuidString
                   ),
                   try await store.verifyLatestHistoryReceipt(
                       source: deviceId,
                       revision: proposal.receiptRevision,
                       digest: proposal.receiptDigest,
                       endHex: proposal.endHex
                   ) {
                    validatedCoveredCandidate = proposal
                    candidateReceiptMatched = true
                    candidateHostSubmitted = true
                }
            }

            asked.idle = isFruitful ? 0 : min(asked.idle + 1, Self.idleCopies)
            asked.fruitful = min(asked.fruitful + (isFruitful ? 1 : 0), 0xFFFF_FFFF)
            let isTheSame = !isFruitful && (
                blocksUnresolvedHold
                || signs == .damage
                || (!records.isEmpty && records.count == known.count && isRelatedAttempt)
            )
            let most = min(max(Self.fruitfulCopies, block.said ?? asked.declaredCount ?? 0), 0xFFFF)
            let isCoveredCandidateHold = validatedCoveredCandidate != nil
            let stopSync = isCoveredCandidateHold || isTheSame || asked.idle >= Self.idleCopies || asked.fruitful > most
            let candidateToWrite = before == nil ? validatedCoveredCandidate : updatedCandidateForPriorHold
            try await write(asked, with: newMarks, hadPriorHold: before != nil, coveredCandidate: candidateToWrite)
            let reason: HistoryHeldReason = signs == .damage ? .frameBroken : .frameMissed
            if let candidate = validatedCoveredCandidate {
                lines.append("Frames: empty clock-changed END matches prior covered receipt (rev=\(candidate.receiptRevision), lacking=\(lacking)). Holding block as covered candidate and stopping this attempt fail-closed.")
            } else if blocksUnresolvedHold {
                lines.append("Frames: prior unresolved block hold is still active (lacking=\(lacking)). Refusing to clear hold on a different or changed END without complete verified coverage.")
            } else if stopSync {
                let why = asked.fruitful > most
                    ? "\(most) copies each brought another record without completing the block."
                    : "Repeated incomplete or damaged copy brought nothing new."
                lines.append("Frames: \(why) Stopping sync retries and holding block (lacking=\(lacking), excess=\(excess), broken=\(block.broken.count)) until a verified complete replay arrives.")
            } else {
                lines.append("Frames: \(lacking) missing, \(excess) excess, \(block.broken.count) damaged"
                    + (ambiguousEventDeficit ? ", ambiguous event cannot fill deficit" : "")
                    + (uncountedDeclared ? ", caller count missing" : "")
                    + (block.lost == .nothing ? "" : ", and bytes came that are no frame")
                    + ". Holding block so the strap sends it again.")
            }
            return Verdict(
                held: reason,
                neverCame: lacking,
                stopSync: stopSync,
                clearHold: false,
                clearHoldViaCandidate: false,
                expectedPriorReceiptForCommit: nil,
                verifiedRecordMarks: records,
                verifiedActualCount: verifiedActual,
                evaluatedCandidateHold: evaluatedCandidateHold,
                candidateReceiptMatched: candidateReceiptMatched,
                candidateHostSubmitted: candidateHostSubmitted,
                candidateRangeEligible: candidateRangeEligible,
                lines: lines
            )
        }

        return Verdict(
            held: nil,
            neverCame: 0,
            stopSync: false,
            clearHold: before != nil,
            clearHoldViaCandidate: clearHoldViaCandidate,
            expectedPriorReceiptForCommit: expectedPriorReceiptForCommit,
            verifiedRecordMarks: records,
            verifiedActualCount: verifiedActual,
            evaluatedCandidateHold: evaluatedCandidateHold,
            candidateReceiptMatched: candidateReceiptMatched,
            candidateHostSubmitted: candidateHostSubmitted,
            candidateRangeEligible: candidateRangeEligible,
            lines: lines
        )
    }

    /// True when a persisted hold exists AND carries a decodable `CoveredHoldCandidate` for this device.
    func hasCoveredCandidateHold() async -> Bool {
        guard let before = try? await lastAsked(), before.records.isEmpty, before.broken.isEmpty,
              let candidate = try? await loadCoveredCandidate() else {
            return false
        }
        return candidate.source == deviceId && candidate.version == CoveredHoldCandidate.currentVersion
    }

    /// Re-verifies right before two-phase Android candidate commit that the persisted hold, candidate,
    /// successor obligation (Blocker 1), ring continuity & single-lap ceiling (Blocker 2), B's full clock
    /// pair including subsec (Blocker 3), and latest durable receipt are still intact and match `attemptId`
    /// (strictly different attempt). Returns the `ExpectedPriorReceiptCheck` for Transaction 2 iff valid.
    func verifyCoveredCandidateStillValid(
        attemptId: UUID,
        freshRange: ExternalTrimRange,
        incomingTrim: UInt32,
        incomingEndHex: String,
        incomingDeclared: Int?,
        incomingVerifiedActual: Int,
        incomingRecordMarks: Set<Int>,
        incomingEndUnix: UInt32?,
        incomingEndSubsec: UInt16?,
        nowUnix: Int
    ) async throws -> ExpectedPriorReceiptCheck? {
        guard let before = try await lastAsked(),
              before.records.isEmpty,
              before.broken.isEmpty,
              let (candidateRaw, candidate) = try await loadCoveredCandidateWithRaw(),
              candidate.isWellFormedForClearance(
                  deviceId: deviceId,
                  askedEndHash: before.end,
                  askedEndBytes: before.endBytes,
                  askedDeclared: before.declaredCount,
                  currentAttemptId: attemptId.uuidString
              ),
              candidate.provesContinuousCoveredAdvance(
                  freshRange: freshRange,
                  incomingTrim: incomingTrim,
                  incomingEndUnix: incomingEndUnix,
                  incomingEndSubsec: incomingEndSubsec,
                  nowUnix: nowUnix
              ),
              candidate.satisfiesSuccessorObligation(
                  endHex: incomingEndHex,
                  said: incomingDeclared,
                  verifiedActual: incomingVerifiedActual,
                  records: incomingRecordMarks
              ) else {
            return nil
        }
        let receiptStillLatest = try await store.verifyLatestHistoryReceipt(
            source: deviceId,
            revision: candidate.receiptRevision,
            digest: candidate.receiptDigest,
            endHex: candidate.endHex
        )
        guard receiptStillLatest else { return nil }
        return ExpectedPriorReceiptCheck(
            revisionKey: HistoryBlockReceipt.revisionKey(for: deviceId),
            revision: candidate.receiptRevision,
            digest: candidate.receiptDigest,
            endHex: candidate.endHex,
            stateKey: coveredCandidateName,
            expectedStateValue: candidateRaw
        )
    }

    /// Clear the persisted unresolved hold (and any covered-candidate link) atomically via Transaction 1.
    func clearHold() async throws {
        try await store.persistStrapHoldAtomically(
            cursors: clearHoldCursorNames.map { StrapHoldWriteEntry(name: $0, value: 0) },
            stateKey: coveredCandidateName,
            stateMutation: .delete
        )
    }

    private func loadCoveredCandidateWithRaw() async throws -> (raw: String, candidate: CoveredHoldCandidate)? {
        guard let raw = try await store.historyStateString(forKey: coveredCandidateName),
              let data = raw.data(using: .utf8),
              let decoded = try? JSONDecoder().decode(CoveredHoldCandidate.self, from: data) else {
            return nil
        }
        return (raw, decoded)
    }

    private func loadCoveredCandidate() async throws -> CoveredHoldCandidate? {
        try await loadCoveredCandidateWithRaw()?.candidate
    }

    /// A number for one frame. Its last four bytes are its own checksum and stay out: a checksum over both is the same for every
    /// intact frame of one length, and for every frame with the same damage.
    private static func mark(of frame: [UInt8], isBroken: Bool) -> Int {
        Int(crc32(frame, 0, max(0, frame.count - 4))) | (isBroken ? brokenBit : 0)
    }

    private static func packEnd(_ bytes: [UInt8]) -> UInt64 {
        var value: UInt64 = 0
        for (index, byte) in bytes.prefix(8).enumerated() {
            value |= UInt64(byte) << UInt64(8 * index)
        }
        return value
    }

    private static func unpackEnd(_ value: UInt64) -> [UInt8] {
        (0..<8).map { UInt8(truncatingIfNeeded: value >> UInt64(8 * $0)) }
    }

    /// The block that the strap was asked for; nil when it was told about one since.
    private func lastAsked() async throws -> Asked? {
        guard let row = try await store.cursor(askedName), row != 0 else { return nil }
        let bits = UInt64(bitPattern: Int64(row))
        func field(_ from: UInt64, _ width: UInt64) -> Int { Int((bits >> from) & ((1 << width) - 1)) }
        let hasEndUnix = (bits & Self.hasEndUnixFlag) != 0
        let hasMeta = (bits & Self.hasMetaFlag) != 0
        let endHash = UInt32(truncatingIfNeeded: bits >> 32)
        var endBytes: [UInt8]?
        var endUnix: UInt32?
        var declaredCount: Int?
        var minExpectedFrames = 0
        if hasMeta {
            if let endRow = try await store.cursor(askedEndName) {
                endBytes = Self.unpackEnd(UInt64(bitPattern: Int64(endRow)))
            }
            if let declRow = try await store.cursor(askedDeclName) {
                let declBits = UInt64(bitPattern: Int64(declRow))
                let rawDecl = Int(declBits & 0xFFFF_FFFF)
                declaredCount = rawDecl > 0 ? rawDecl : nil
                if hasEndUnix {
                    endUnix = UInt32(truncatingIfNeeded: declBits >> 32)
                }
            }
            minExpectedFrames = max(0, try await store.cursor(askedMinName) ?? 0)
        }
        var asked = Asked(
            end: endHash,
            endBytes: endBytes,
            endUnix: endUnix,
            declaredCount: declaredCount,
            minExpectedFrames: minExpectedFrames
        )
        asked.signs = Signs(rawValue: field(0, 4))
        asked.idle = field(4, 2)
        asked.rows = field(16, 16)
        let cut = try await store.cursor(askedCutName) ?? 0
        (asked.from, asked.fruitful) = (cut >> 32, cut & 0xFFFF_FFFF)
        for place in 0..<asked.rows {
            guard let mark = try await store.cursor(cameName(place)) else { continue }
            asked.came.insert(mark)
            if place >= asked.from { asked.underEnd.insert(mark) }
        }
        if let declared = asked.declaredCount {
            asked.minExpectedFrames = declared
        }
        return asked
    }

    /// Transaction 1 (Blocker 8): persists ALL `strap_asked_*` hold cursors AND the
    /// `strap_asked_covered_candidate.v1:*` state mutation inside ONE atomic SQLite `durableWrite` transaction.
    /// Zero crash window where a marker exists without a hold or a hold exists without its marker.
    private func write(
        _ asked: Asked,
        with new: Set<Int>,
        hadPriorHold: Bool,
        coveredCandidate: CoveredHoldCandidate?
    ) async throws {
        let stateMutation: HistoryStateMutation
        if let coveredCandidate {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            let data = try encoder.encode(coveredCandidate)
            stateMutation = .set(String(decoding: data, as: UTF8.self))
        } else if !hadPriorHold {
            stateMutation = .delete
        } else {
            stateMutation = .unchanged
        }
        var entries: [StrapHoldWriteEntry] = []
        var place = asked.rows
        for mark in new.sorted() where place < 0xFFFF {
            entries.append(StrapHoldWriteEntry(name: cameName(place), value: mark))
            place += 1
        }
        entries.append(StrapHoldWriteEntry(name: askedCutName, value: asked.from << 32 | asked.fruitful))
        if let endBytes = asked.endBytes, endBytes.count == 8 {
            entries.append(StrapHoldWriteEntry(name: askedEndName, value: Int(truncatingIfNeeded: Self.packEnd(endBytes))))
        }
        let declBits = (UInt64(asked.endUnix ?? 0) << 32) | UInt64(UInt32(clamping: asked.declaredCount ?? 0))
        entries.append(StrapHoldWriteEntry(name: askedDeclName, value: Int(truncatingIfNeeded: declBits)))
        let persistedMin = asked.declaredCount ?? max(0, asked.minExpectedFrames)
        entries.append(StrapHoldWriteEntry(name: askedMinName, value: max(0, persistedMin)))
        let clampedIdle = min(max(asked.idle, 0), Self.idleCopies)
        let flags: UInt64 = (asked.endBytes != nil ? Self.hasMetaFlag : 0) | (asked.endUnix != nil ? Self.hasEndUnixFlag : 0)
        let bits = UInt64(asked.end) << 32 | UInt64(min(place, 0xFFFF)) << 16 | flags | UInt64(clampedIdle) << 4 | UInt64(asked.signs.rawValue)
        entries.append(StrapHoldWriteEntry(name: askedName, value: Int(truncatingIfNeeded: bits)))
        try await store.persistStrapHoldAtomically(
            cursors: entries,
            stateKey: coveredCandidateName,
            stateMutation: stateMutation
        )
    }
}
