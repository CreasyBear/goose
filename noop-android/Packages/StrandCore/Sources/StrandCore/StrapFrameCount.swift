import Foundation
import WhoopProtocol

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
struct StrapFrameCount {
    let store: BackfillStoreWriting
    let deviceId: String

    /// What the phone saw go wrong on the way.
    enum Lost: Equatable {
        case nothing
        /// Bytes came between the frames of this block and became none.
        case inTheBlock
        /// Something is missing, and nobody can say of which block it is.
        case somewhere
    }

    struct Block {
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
        let family: DeviceFamily
        /// Per-frame GATT notification channel provenance for `frames` (defaults to `.unknown`).
        let frameOrigins: [[UInt8]: StrapFrameOrigin]
        /// Normalized type-48 event keys seen on `.eventChannel` (`04`) during this piece.
        let liveChannelEventKeys: Set<[UInt8]>
        /// Wrap-safe circular ring range reported by a correlated, successful `GET_DATA_RANGE` reply;
        /// used only to clear an obsolete persisted hold when the strap itself externally trimmed past `before.trimCursor`.
        let externalRange: ExternalTrimRange?

        init(frames: Set<[UInt8]>, elsewhere: Int?, said: Int?, lost: Lost,
             broken: Set<[UInt8]>, end: [UInt8], endUnix: UInt32?, family: DeviceFamily,
             frameOrigins: [[UInt8]: StrapFrameOrigin] = [:],
             liveChannelEventKeys: Set<[UInt8]> = [],
             externalRange: ExternalTrimRange? = nil) {
            self.frames = frames
            self.elsewhere = elsewhere
            self.said = said
            self.lost = lost
            self.broken = broken
            self.end = end
            self.endUnix = endUnix
            self.family = family
            self.frameOrigins = frameOrigins
            self.liveChannelEventKeys = liveChannelEventKeys
            self.externalRange = externalRange
        }
    }

    struct Verdict {
        /// Why the block has to be held, and nil when the strap may be told.
        let held: HistoryHeldReason?
        /// How many frames its END says did not arrive intact. Always 0 when `held == nil`.
        var neverCame = 0
        /// True when repeated loss or damage reached the retry cap and the sync should stop until a verified complete replay.
        var stopSync = false
        /// True when a prior persisted unresolved hold has been satisfied and must be cleared ONLY after durable receipt + cursor writes succeed.
        var clearHold = false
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
        //      `lost == .nothing`).
        var blocksUnresolvedHold = false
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
                   range.provesExternallyTrimmed(heldTrim: heldTrim, incomingTrim: incomingTrim) {
                    satisfiesExternalTrimAdvance = true
                    lines.append("Frames: prior unresolved block hold (trim=\(heldTrim)) is obsolete because strap range advanced to [read=\(range.readPointer), write=\(range.writePointer), cap=\(range.capacity)). Clearing stale hold and advancing to trim=\(incomingTrim) with a history gap.")
                } else {
                    satisfiesExternalTrimAdvance = false
                }
                if !(satisfiesSameBlock || satisfiesSupersetCut || satisfiesExternalTrimAdvance) {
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
            }

            asked.idle = isFruitful ? 0 : min(asked.idle + 1, Self.idleCopies)
            asked.fruitful = min(asked.fruitful + (isFruitful ? 1 : 0), 0xFFFF_FFFF)
            let isTheSame = !isFruitful && (
                blocksUnresolvedHold
                || signs == .damage
                || (!records.isEmpty && records.count == known.count && isRelatedAttempt)
            )
            let most = min(max(Self.fruitfulCopies, block.said ?? asked.declaredCount ?? 0), 0xFFFF)
            let stopSync = isTheSame || asked.idle >= Self.idleCopies || asked.fruitful > most
            try await write(asked, with: newMarks)
            let reason: HistoryHeldReason = signs == .damage ? .frameBroken : .frameMissed
            if blocksUnresolvedHold {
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
            return Verdict(held: reason, neverCame: lacking, stopSync: stopSync, clearHold: false, lines: lines)
        }

        return Verdict(held: nil, neverCame: 0, stopSync: false, clearHold: before != nil, lines: lines)
    }

    /// Clear the persisted unresolved hold ONLY after durable receipts and trim cursor writes have succeeded.
    func clearHold() async throws {
        try await store.setCursor(askedName, 0)
        try await store.setCursor(askedCutName, 0)
        try await store.setCursor(askedEndName, 0)
        try await store.setCursor(askedDeclName, 0)
        try await store.setCursor(askedMinName, 0)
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

    /// 32 bits for the END hash, 16 for the number of rows of `cameName`, 1 for `hasMeta`, 1 for `hasEndUnix`, 2 for `idle`,
    /// and 4 for `signs`. This row comes last so a crash before it leaves the previous note intact (or none).
    private func write(_ asked: Asked, with new: Set<Int>) async throws {
        var place = asked.rows
        for mark in new.sorted() where place < 0xFFFF {
            try await store.setCursor(cameName(place), mark)
            place += 1
        }
        try await store.setCursor(askedCutName, asked.from << 32 | asked.fruitful)
        if let endBytes = asked.endBytes, endBytes.count == 8 {
            try await store.setCursor(askedEndName, Int(truncatingIfNeeded: Self.packEnd(endBytes)))
        }
        let declBits = (UInt64(asked.endUnix ?? 0) << 32) | UInt64(UInt32(clamping: asked.declaredCount ?? 0))
        try await store.setCursor(askedDeclName, Int(truncatingIfNeeded: declBits))
        let persistedMin = asked.declaredCount ?? max(0, asked.minExpectedFrames)
        try await store.setCursor(askedMinName, max(0, persistedMin))
        let clampedIdle = min(max(asked.idle, 0), Self.idleCopies)
        let flags: UInt64 = (asked.endBytes != nil ? Self.hasMetaFlag : 0) | (asked.endUnix != nil ? Self.hasEndUnixFlag : 0)
        let bits = UInt64(asked.end) << 32 | UInt64(min(place, 0xFFFF)) << 16 | flags | UInt64(clampedIdle) << 4 | UInt64(asked.signs.rawValue)
        try await store.setCursor(askedName, Int(truncatingIfNeeded: bits))
    }
}
