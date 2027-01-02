import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

// MARK: - BackfillStoreWriting protocol

/// The async subset the Backfiller needs. Plain async protocol (not @MainActor) so both the
/// real WhoopStore actor and a @MainActor SpyBackfillStore in tests can satisfy it.
public protocol BackfillStoreWriting: AnyObject, Sendable {
    @discardableResult
    func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int,
            spo2: Int, skinTemp: Int, resp: Int, gravity: Int)
    #if canImport(Compression)
    // The raw outbox exists only where Compression does (see `RawOutbox.swift`); elsewhere raw capture is off.
    func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws
    #endif
    func recordHistoryReceipt(_ entry: HistoryBlockReceipt.Entry) async throws -> Int
    func commitHistoryBlockClearingHold(
        _ entry: HistoryBlockReceipt.Entry,
        trimCursor: Int,
        clearHoldCursors: [String],
        clearStateKey: String?,
        expectedPriorReceipt: ExpectedPriorReceiptCheck?,
        permit: HistoryCommitPermit?
    ) async throws -> Int
    func persistStrapHoldAtomically(
        cursors: [StrapHoldWriteEntry],
        stateKey: String,
        stateMutation: HistoryStateMutation
    ) async throws
    func hasPersistedStrapHold(for deviceId: String) async throws -> Bool
    func clearPersistedStrapHoldAtomically(for deviceId: String) async throws -> Bool
    func verifyLatestHistoryReceipt(source: String, revision: Int, digest: String, endHex: String) async throws -> Bool
    func historyStateString(forKey key: String) async throws -> String?
    func setHistoryStateString(_ value: String?, forKey key: String) async throws
    func setCursor(_ name: String, _ value: Int) async throws
    func cursor(_ name: String) async throws -> Int?
    /// The id that a strap has now, when it was `deviceId` once (`WhoopStore.idNow`).
    func idNow(of deviceId: String) async throws -> String
}

extension BackfillStoreWriting {
    /// Writers with only a session-local cursor use the block sequence as their revision.
    /// Persistent writers journal the pending END separately from the trim cursor.
    public func recordHistoryReceipt(_ entry: HistoryBlockReceipt.Entry) async throws -> Int { entry.sequence }

    /// Fallback for minimal non-persistent test spies (`WhoopStore` & `GooseStrapStoreWriter` override
    /// with ONE atomic SQLite `durableWrite` transaction).
    public func commitHistoryBlockClearingHold(
        _ entry: HistoryBlockReceipt.Entry,
        trimCursor: Int,
        clearHoldCursors: [String],
        clearStateKey: String?,
        expectedPriorReceipt: ExpectedPriorReceiptCheck?,
        permit: HistoryCommitPermit?
    ) async throws -> Int {
        if let permit, !permit.consumeIfValid() {
            throw CoreStoreError.unavailable("History commit permit invalidated")
        }
        let rev = try await recordHistoryReceipt(entry)
        try await setCursor(WhoopStore.strapTrimCursor, trimCursor)
        if let clearStateKey {
            try await setHistoryStateString(nil, forKey: clearStateKey)
        }
        for name in clearHoldCursors {
            try await setCursor(name, 0)
        }
        return rev
    }

    /// Fallback for minimal non-persistent test spies (`WhoopStore` & `GooseStrapStoreWriter` override
    /// with ONE atomic SQLite `durableWrite` transaction).
    public func persistStrapHoldAtomically(
        cursors: [StrapHoldWriteEntry],
        stateKey: String,
        stateMutation: HistoryStateMutation
    ) async throws {
        switch stateMutation {
        case .unchanged:
            break
        case .set(let value):
            try await setHistoryStateString(value, forKey: stateKey)
        case .delete:
            try await setHistoryStateString(nil, forKey: stateKey)
        }
        for entry in cursors {
            try await setCursor(entry.name, entry.value)
        }
    }

    /// Fail-closed default for minimal non-persistent test spies.
    public func hasPersistedStrapHold(for deviceId: String) async throws -> Bool { false }
    public func clearPersistedStrapHoldAtomically(for deviceId: String) async throws -> Bool { false }
    public func verifyLatestHistoryReceipt(source: String, revision: Int, digest: String, endHex: String) async throws -> Bool { false }
    public func historyStateString(forKey key: String) async throws -> String? { nil }
    public func setHistoryStateString(_ value: String?, forKey key: String) async throws {}

    /// For a store in which no strap ever gets another id.
    public func idNow(of deviceId: String) async throws -> String { deviceId }
}

extension WhoopStore: BackfillStoreWriting {}

// MARK: - HistoryBasis

/// What the records of one history block are judged by: whether their time can be right, and what it becomes.
/// On Android two readers see each block, this one and Kotlin's, and a record that only one of them refuses is
/// either stored on a wrong day or kept nowhere. So Kotlin sends the values it uses along with the block's END
/// (Kotlin `StrapHistoryBasis`). On iOS there is one reader, and nobody calls `judge(by:)`.
public struct HistoryBasis: Sendable, Equatable {
    /// The strap's clock and the phone's, read at the same moment; nil when the strap has not said.
    public let clock: ClockRef?
    /// The strap's own oldest and newest record, when it has said.
    public let oldestUnix: Int?, newestUnix: Int?
    /// The time now. No record can be younger.
    public let nowUnix: Int
    /// How many frames the caller has kept for itself since the last START or END and not handed over. Nil when it does not
    /// say, and then nobody can count the frames of the block (`StrapFrameCount`).
    public let keptElsewhere: Int?
    /// Optional wrap-safe circular ring range confirmed by a correlated, successful `GET_DATA_RANGE`
    /// reply for clearing obsolete persisted holds after an external trim (official app sync or ring wrap).
    public let externalRange: ExternalTrimRange?
    public init(clock: ClockRef?, oldestUnix: Int?, newestUnix: Int?, nowUnix: Int,
                keptElsewhere: Int? = nil, externalRange: ExternalTrimRange? = nil) {
        self.clock = clock
        self.oldestUnix = oldestUnix; self.newestUnix = newestUnix; self.nowUnix = nowUnix
        self.keptElsewhere = keptElsewhere
        self.externalRange = externalRange
    }
}

// MARK: - Backfiller

/// Historical-offload state machine (idle / backfilling).
///
/// Per-chunk local safe-trim invariant:
///   decode known → await insert (decoded durable) →
///   await archive every frame that became no row (if any) → await enqueueRawBatch (raw durable, if enabled) →
///   await setCursor(strap_trim) →
///   ackTrim (link-layer confirmed ack to strap)
///
/// The ack lets the strap free the whole block, so before it every frame of the block is a stored row, or is in
/// the archive as it came. Only the strap's debug text, its bookkeeping and replies to commands are neither.
/// A chunk is forgotten only after decoded AND raw are both locally durable AND the ack
/// (.withResponse) is link-layer confirmed. Never waits on the server.
@MainActor
public final class Backfiller {
    /// (parsed frames, deviceClockRef, wallClockRef, sessionOldestUnix?, sessionNewestUnix?) → Streams.
    /// The trailing session-range markers are the strap's GET_DATA_RANGE oldest/newest for THIS sync
    /// (#547 session-relative gate); nil when the range isn't known yet (the absolute-only floor applies).
    public typealias Extractor = @Sendable ([ParsedFrame], Int, Int, DeviceFamily, Int?, Int?) -> Streams

    private let store: BackfillStoreWriting
    /// Device id offloaded chunks persist under. MUTABLE so a WHOOP↔WHOOP switch
    /// (BLEManager.setActiveDeviceId) re-attributes the next finishChunk persist immediately, rather
    /// than freezing the id captured at construction. Single-WHOOP never switches, so this stays
    /// "my-whoop" exactly as a `let` would have.
    public var deviceId: String {
        // The range is what one strap said about its own records.
        didSet {
            guard deviceId != oldValue else { return }
            if isBackfilling { timeoutFired(); linkEnded() }
            forgetRange()
            (strapTimes, unheard) = (nil, [])
        }
    }
    /// Confirms one HISTORY_END chunk to the strap. Carries both the trim cursor (= first u32
    /// of end_data, used for the `strap_trim` cursor) and the 8-byte `end_data` (= the raw
    /// HISTORY_END metadata.data[10:18]) that the high-freq-sync ack form requires verbatim.
    private let ackTrim: (_ trim: UInt32, _ endData: [UInt8]) -> Void
    /// #1635: one offload chunk's accepted-row counts, handed up so `BLEManager` can tally them per LINK.
    /// The offload is the only path that banks gravity/resp/skinTemp/SpO2/steps, so a link summary
    /// without it cannot tell an unbonded strap — which defers backfill — from a healthy one.
    private let onBankedOffload: (_ counts: (hr: Int, rr: Int, events: Int, battery: Int,
                                             spo2: Int, skinTemp: Int, resp: Int, gravity: Int)) -> Void
    /// A test's own reader; nil is `extractHistoricalStreams`.
    private let extract: Extractor?
    private let subLagInterp: @Sendable () -> Bool
    /// Research toggle. When false (DEFAULT) no raw frames are persisted — the chunk's
    /// decoded streams are still durable and the trim is still acked (decoded is the product of
    /// record). Injected for tests; backed by UserDefaults in the production init site.
    private let enableRawCapture: Bool

    /// Whether raw block retention (`enqueueRawBatch`) is enabled on this backfiller instance.
    public var rawCaptureEnabled: Bool { enableRawCapture }

    /// True only when the most recently acknowledged chunk had its raw frames durably stored
    /// (or carried zero frames to archive). Checked at the host send barrier alongside attempt consent.
    public private(set) var lastAckChunkRawDurable = false

    /// The clock reference set by BLEManager when GET_CLOCK confirms. Only the strap's own answer moves a record;
    /// without one, or with a guess, the records keep the time they say (`HistorySyncAnswer.blocksWithoutClock`).
    ///
    /// Each answer is kept for its strap (`StrapTimes`), and a record is dated by all of them. On Android the core keeps them when
    /// the phone asks what to do about the clock (`clock.answer`), and nothing is set here.
    public var clockRef: ClockRef? {
        didSet { if clockRef != oldValue { heard(clockRef) } }
    }
    /// For an answer that this connection's history is not read by, such as the one after the clock was set.
    public func heard(_ said: ClockRef?) {
        if let said, said.source == .strapAnswer, !unheard.contains(said) { unheard.append(said) }
    }
    /// Answers that are not kept yet.
    private var unheard: [ClockRef] = []
    /// What is known of this strap's clock; nil until the next block asks.
    private var strapTimes: StrapTimes?

    /// When it cannot be read or written, the block is read by the answer of this connection, and the next one tries again.
    private func timesOfThisStrap() async -> StrapTimes {
        let said = unheard, owner = deviceId
        let known: StrapTimes?
        if !said.isEmpty {
            known = try? await StrapTimes.hear(said, from: owner, in: store)
        } else if let strapTimes {
            return strapTimes
        } else {
            known = try? await StrapTimes.of(owner, in: store)
        }
        guard owner == deviceId else { return known ?? StrapTimes() }
        if known != nil { unheard.removeAll { said.contains($0) } }
        strapTimes = known
        return known ?? StrapTimes()
    }

    /// #547 SESSION-RELATIVE gate: the strap's own GET_DATA_RANGE oldest/newest banked-record markers for
    /// the CURRENT offload, set by BLEManager when the range reply lands. A record dated months outside this
    /// window is wandering-clock pollution even if it clears the absolute 2023-11 floor, so the ingest gate
    /// rejects it. nil (both) until the range is known — the gate then falls back to the absolute floor only,
    /// so behaviour is unchanged on the no-range / replay paths. Reset in `begin` when `rangeReadUnix` is nil.
    public var sessionOldestUnix: Int?
    public var sessionNewestUnix: Int?
    /// When the phone read those two. A WHOOP 4.0 says them once, at connect, and syncs many times after that. With
    /// this the range is good for all of them (`isInStrapRange`); without it nobody knows how old the range is, and
    /// `begin` lets go of it.
    public var rangeReadUnix: Int?
    /// Wrap-safe ring range confirmed by a correlated, successful `GET_DATA_RANGE` reply (or Android JNI);
    /// clears obsolete persisted holds only when circular ring math proves the strap moved past the held block.
    public var externalRange: ExternalTrimRange?
    /// Fresh correlated `GET_DATA_RANGE` strictly obtained for THIS active sync attempt (never from a link cache).
    /// Required for covered-candidate hold clearance; always cleared on `begin()`, `linkEnded()`, `timeoutFired()`, and device switch.
    private var freshExternalRangeForAttempt: ExternalTrimRange?

    /// Records a fresh correlated `GET_DATA_RANGE` snapshot strictly for the current sync attempt.
    public func recordFreshExternalRange(_ range: ExternalTrimRange?) {
        freshExternalRangeForAttempt = range
        externalRange = range
    }

    /// When true (Android `ShadowSession`), clearing ANY persisted hold (covered-candidate OR ordinary
    /// exact-replay / superset / external-trim — Blocker 6) pauses before committing receipt / `strap_trim` /
    /// hold clearance and returns a fail-closed provisional verdict (`pendingHostRawConfirm == true`) until
    /// the host confirms ACK permission (`mayTell`) and verified provisional raw archive durability via
    /// `confirmPendingCandidateClearance(...)`.
    public var deferCandidateClearanceUntilHostRawConfirmed = false

    /// Host gate evaluated before clearing ANY persisted hold or advancing `strap_trim` (Blocker 6).
    /// On iOS, wired to require live consent (`historyAckEnabled`, not Sample mode, active attempt snapshot,
    /// raw retention enabled). Defaults to `{ true }` for direct tests and Android (which enforces `mayTell`
    /// in two-phase Phase 2).
    public var mayClearHoldAndAdvanceTrim: () -> Bool = { true }

    private func forgetRange() {
        sessionOldestUnix = nil
        sessionNewestUnix = nil
        rangeReadUnix = nil
        externalRange = nil
        freshExternalRangeForAttempt = nil
    }
    /// The moment no record can be younger than; nil is the phone's clock when the block is read.
    private var readNow: Int?
    /// `HistoryBasis.keptElsewhere` of the block that is open. A caller that never says it hands over every frame.
    private var keptElsewhere: Int? = 0

    /// Reads the next block by the same values as the caller's own reader.
    public func judge(by basis: HistoryBasis) {
        clockRef = basis.clock
        sessionOldestUnix = basis.oldestUnix
        sessionNewestUnix = basis.newestUnix
        rangeReadUnix = nil     // the caller's own reader takes the range as it stands
        if let range = basis.externalRange { externalRange = range }
        readNow = basis.nowUnix
        keptElsewhere = basis.keptElsewhere
    }

    /// True while a historical offload session is active.
    public private(set) var isBackfilling = false

    /// Buffered data frames for the current open chunk (between START and END).
    private var chunk: [[UInt8]] = []
    /// Whether a START has been received and we're accumulating a chunk.
    private var chunkOpen = false
    // A later ACK could trim through a short END. Keep this attempt receive-only after one.
    private var sawShortEnd = false
    /// A block of this sync closed without the eight bytes that tell the strap: its END was short, or the strap ended the sync with
    /// records in it. Debug text or an event behind the last END is none.
    private var hasUntoldBlock = false
    /// What came since the strap last said START or END. The number in an END is about these frames (`StrapFrameCount`).
    private struct Piece {
        /// Where in `chunk` they begin.
        var first = 0
        /// Frames of the open block stand before its START, and no END said how many there are of them.
        var hasMoreBefore = false
        /// Something came that became no frame.
        var hasLost = false
        /// Per-frame GATT notification channel provenance within this piece.
        /// Mixed origins for identical raw bytes degrade fail-closed to `.unknown`.
        var frameOrigins: [[UInt8]: StrapFrameOrigin] = [:]
        /// Normalized type-48 event keys received on `.eventChannel` (`04`) during this piece.
        var liveChannelEventKeys: Set<[UInt8]> = []

        mutating func recordOrigin(_ origin: StrapFrameOrigin, for frame: [UInt8]) {
            if let existing = frameOrigins[frame] {
                if existing != origin { frameOrigins[frame] = .unknown }
            } else {
                frameOrigins[frame] = origin
            }
        }
    }
    private var piece = Piece()
    /// The last accepted END since a START. The strap repeats an END that nobody answered.
    private var lastAcceptedEnd: End?
    /// Last accepted END in this attempt kept solely for redacted adjacent-END diagnostics (never grants waivers).
    private var previousAcceptedEndForDiag: End?
    private var sawStartSinceLastAcceptedEnd = false

    /// Exact scope identifying the most recently committed contiguous W5 nonempty receipt awaiting or holding
    /// host raw-durability + BLE ACK submission confirmation.
    public struct HostAckSubmissionScope: Equatable, Sendable {
        public let source: String
        public let generation: Int
        public let attempt: UUID
        public let sequence: Int
        public let revision: Int
        public let digest: String
        public let end: [UInt8]
    }

    private struct CoveredReceiptState {
        let receipt: HistoryBlockReceipt
        let family: DeviceFamily
        let end: End
        let priorRange: ExternalTrimRange
        var hostSubmitted: Bool
    }
    private var lastCoveredReceipt: CoveredReceiptState?

    private struct PendingCandidateClearance {
        let token: Int
        let source: String
        let linkGeneration: Int
        let owner: UUID
        let sequence: Int
        let frames: [[UInt8]]
        let expectedHostRawFrameCount: Int
        let expectedHostRawByteSize: Int64
        let found: HistoryFindings
        let cursor: UInt32
        let endData: [UInt8]
        let end: End
        let digest: String
        let clearHoldViaCandidate: Bool
        let freshRange: ExternalTrimRange?
        let verifiedRecordMarks: Set<Int>
        let verifiedActualCount: Int
        let nowUnix: Int
        let adjacentEndDiag: AdjacentEndDiagnostics?
    }
    private var pendingCandidateClearance: PendingCandidateClearance?

    /// Read-only scope of the most recent contiguous W5 covered receipt for host ACK confirmation.
    public var pendingHostAckSubmissionScope: HostAckSubmissionScope? {
        guard let covered = lastCoveredReceipt else { return nil }
        return HostAckSubmissionScope(
            source: covered.receipt.source,
            generation: covered.receipt.generation,
            attempt: covered.receipt.attempt,
            sequence: covered.receipt.sequence,
            revision: covered.receipt.revision,
            digest: covered.receipt.digest,
            end: covered.receipt.end
        )
    }

    /// True when the store currently holds a persisted covered-candidate hold for `deviceId`.
    public func hasCoveredCandidateHold() async -> Bool {
        await StrapFrameCount(store: store, deviceId: deviceId).hasCoveredCandidateHold()
    }

    /// Records host confirmation that BOTH raw-archive durability (`rawDurable == true`) AND BLE ACK
    /// submission (`SENT` / accepted write) succeeded for the exact last contiguous W5 covered receipt.
    /// Fails closed (`false`) on any scope, sequence, token, digest, or state mismatch.
    @discardableResult
    public func confirmHostAckSubmitted(
        source: String? = nil,
        generation: Int? = nil,
        attempt: UUID? = nil,
        sequence: Int,
        revision: Int? = nil,
        digest: String,
        end: [UInt8],
        rawDurable: Bool
    ) -> Bool {
        guard isBackfilling, !hasHeld, !persistStalled, !sawShortEnd, !missed, !piece.hasLost,
              chunk.isEmpty, pendingCandidateClearance == nil,
              rawDurable, end.count == 8, !digest.isEmpty,
              var covered = lastCoveredReceipt,
              covered.family == .whoop5,
              covered.receipt.source == deviceId,
              covered.receipt.sequence == sequence,
              covered.receipt.sequence == contiguous,
              covered.receipt.digest == digest,
              covered.receipt.end == end else {
            return false
        }
        if let source, source != covered.receipt.source { return false }
        if let generation, generation != covered.receipt.generation { return false }
        if let attempt, attempt != covered.receipt.attempt { return false }
        if let revision, revision != covered.receipt.revision { return false }
        covered.hostSubmitted = true
        lastCoveredReceipt = covered
        return true
    }

    /// Phase 2 of Android two-phase hold clearance (Blocker 6 generalized for BOTH covered-candidate AND
    /// ordinary hold clearances): commits durable receipt, `strap_trim`, and hold clearance atomically inside
    /// ONE SQLite transaction (Blocker 8) guarded by `permit` (Blocker 7) ONLY after the host confirms
    /// ACK permission and provisional raw archive durability for block `B` with matching scope, digest,
    /// token, frame count, byte size, and non-empty raw SHA-256.
    public func confirmPendingCandidateClearance(
        sequence: Int,
        end: [UInt8],
        digest: String,
        frameCount: Int,
        byteSize: Int64,
        rawSha256: String,
        permit: HistoryCommitPermit? = nil
    ) async -> HistoryBlockAnswer {
        guard let pending = pendingCandidateClearance else {
            hasHeld = true
            return HistoryBlockAnswer(heldBecause: .unknownBlock)
        }
        pendingCandidateClearance = nil

        func fail(_ reason: HistoryHeldReason) -> HistoryBlockAnswer {
            hasHeld = true
            var ans = HistoryBlockAnswer(.held(because: reason), pending.found)
            ans.stalled = persistStalled
            ans.adjacentEndDiag = pending.adjacentEndDiag
            return ans
        }

        guard permit?.isValid != false else {
            log?("Backfill: host Phase 2 commit permit invalidated before commit (trim=\(pending.cursor)) — preserving prior hold fail-closed.")
            return fail(.syncOver)
        }

        let validSha = (pending.expectedHostRawFrameCount == 0 && rawSha256.isEmpty)
            || (rawSha256.count == 64 && rawSha256.utf8.allSatisfy {
                ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102)
            })
        guard !Task.isCancelled,
              !storeReplaced(),
              pending.token == session,
              pending.source == deviceId,
              pending.owner == attempt,
              pending.linkGeneration == linkGeneration,
              !hasHeld,
              !persistStalled,
              !sawShortEnd,
              pending.sequence == sequence,
              pending.sequence == contiguous + 1,
              pending.endData == end,
              pending.digest == digest,
              frameCount == pending.expectedHostRawFrameCount,
              byteSize == pending.expectedHostRawByteSize,
              validSha,
              let incomingTrim = StrapFrameCount.trimCursor(in: pending.endData) else {
            log?("Backfill: host raw-durability confirmation failed validation for pending hold clearance (trim=\(pending.cursor)) — preserving prior hold fail-closed.")
            return fail(.rawNotStored)
        }

        let frameCountChecker = StrapFrameCount(store: store, deviceId: deviceId)
        do {
            var expectedPriorReceipt: ExpectedPriorReceiptCheck? = nil
            if pending.clearHoldViaCandidate {
                guard let freshRange = pending.freshRange,
                      let verifiedPrior = try await frameCountChecker.verifyCoveredCandidateStillValid(
                          attemptId: pending.owner,
                          freshRange: freshRange,
                          incomingTrim: incomingTrim,
                          incomingEndHex: pending.endData.hexLower,
                          incomingDeclared: pending.end.frames,
                          incomingVerifiedActual: pending.verifiedActualCount,
                          incomingRecordMarks: pending.verifiedRecordMarks,
                          incomingEndUnix: pending.end.unix,
                          incomingEndSubsec: pending.end.subsec,
                          nowUnix: pending.nowUnix
                      ) else {
                    log?("Backfill: covered candidate state changed before host raw confirmation (trim=\(pending.cursor)) — preserving prior hold fail-closed.")
                    return fail(.earlierBlockHeld)
                }
                expectedPriorReceipt = verifiedPrior
            }
            guard permit?.isValid != false,
                  pending.token == session, pending.source == deviceId, !storeReplaced(), !Task.isCancelled else {
                return fail(.syncOver)
            }
            let receipt = try await HistoryBlockReceipt.persistClearingHold(
                store: store,
                source: pending.source,
                frames: pending.frames,
                rows: pending.found.newRows,
                generation: pending.linkGeneration,
                attempt: pending.owner,
                sequence: pending.sequence,
                end: pending.endData,
                trimCursor: Int(pending.cursor),
                clearHoldCursors: frameCountChecker.clearHoldCursorNames,
                clearStateKey: frameCountChecker.coveredCandidateName,
                expectedPriorReceipt: expectedPriorReceipt,
                permit: permit
            )
            guard pending.token == session, !sawShortEnd, !Task.isCancelled, !storeReplaced(), !hasHeld, !persistStalled,
                  let grant = AckAuthority(receipt, end: pending.endData, source: deviceId,
                                           generation: linkGeneration, attempt: attempt, after: contiguous) else {
                return fail(.earlierBlockHeld)
            }
            contiguous = grant.receipt.sequence
            lastAckChunkRawDurable = true
            lastAcceptedEnd = pending.end
            previousAcceptedEndForDiag = pending.end
            sawStartSinceLastAcceptedEnd = false
            lastCoveredReceipt = makeCoveredReceiptState(receipt: receipt, end: pending.end, frames: pending.frames)
            ackTrim(pending.cursor, grant.end)
            lastAckedTrim = pending.cursor
            var answer = HistoryBlockAnswer(.tell(endData: pending.endData.hexLower), pending.found)
            answer.adjacentEndDiag = pending.adjacentEndDiag
            return answer
        } catch {
            if permit?.isActive == false || outlived(pending.token, trim: String(pending.cursor), stored: !pending.frames.isEmpty) {
                return fail(.syncOver)
            }
            log?("Backfill: failed to commit atomic two-phase hold clearance (trim=\(pending.cursor)): \(error) — preserving prior hold fail-closed.")
            persistStalled = true
            return fail(.cursorNotStored)
        }
    }
    /// Something of this sync is nowhere but on the strap, and nobody can say of which block it is. The next END is held for it.
    private var missed = false
    /// An END of this sync was held, although everything that came is stored. An END stands for every frame before it, and by
    /// the answer the strap may free them all. So no later one of this sync is told either. A new sync brings all of it again.
    private var hasHeld = false
    /// Moves when the next offload session begins or the link ends (`begin()`, `linkEnded()`). A chunk's END
    /// reads it on entry and again after each await, and stops when it moved: an END that outlived its session
    /// writes nothing into the next one's state, archives nothing and acks nothing. Rows it already stored stay
    /// and dedupe when the strap re-sends the chunk. The idle timeout does not move it: an END still writing when
    /// that fires is on the same link with no session after it, so its ack is honest, and stranding it would
    /// re-send the chunk into the same slow write every session. Adapted from ayiskakov/noop (W06-135).
    private var session = 0
    private let sessionClock: GooseClock
    private var linkGeneration = 0
    private var attempt = UUID()
    private var nextSequence = 1
    private var contiguous = 0
    private struct AckAuthority: Sendable, Equatable {
        let receipt: HistoryBlockReceipt
        let end: [UInt8]

        init?(_ receipt: HistoryBlockReceipt, end: [UInt8], source: String,
              generation: Int, attempt: UUID, after: Int) {
            guard receipt.source == source, receipt.generation == generation, receipt.attempt == attempt,
                  receipt.sequence == after + 1, receipt.end == end, end.count == 8 else { return nil }
            self.receipt = receipt
            self.end = end
        }
    }
    /// Whether a restore has replaced the database under this process. The app wires it to
    /// `LiveStoreReplacement`; a seam so the held-ack path is testable without latching the test host for good.
    public var storeReplaced: () -> Bool = { false }
    /// Strap family for the current offload, set at begin(). Drives family-aware frame parsing (WHOOP 5/MG
    /// records sit at +4 offsets vs WHOOP 4.0) and the end_data slice the ack needs. Captured at begin()
    /// rather than init so it's correct even if the Backfiller was constructed before the strap was known.
    public private(set) var family: DeviceFamily = .whoop4

    /// Diagnostic sink (strap log). Surfaces historical records whose firmware layout we can't decode.
    private let log: ((String) -> Void)?
    /// Versions already reported this session, so the diagnostic logs each once (no spam).
    private var loggedUnmappedVersions: Set<Int> = []
    /// #1992: reject frames still allowed to hex-dump (see `hexDumpAllowance`).
    ///
    /// Deliberately NOT reset in `begin()`, for the same reason as `lastAckedTrim`: the thing being
    /// protected is the ROLLING LOG, which belongs to the process, not to one offload session. The
    /// auto-continue re-kicks up to 24 sessions per connection, so a per-session budget would allow
    /// 24 x 24 frames and flood the buffer exactly as before, which is the shape the reporter hit.
    public private(set) var rejectHexBudget = Backfiller.rejectHexDumpBudget
    /// Reject frames seen this session, so the suppression line can say what it stopped showing.
    private var rejectFramesSeen = 0
    private var rejectHexSuppressedNoted = false

    /// Per-session persistence tally — the success-side observability the log forensics flagged as the
    /// blind spot (#150): we logged FAILURES (decoded-to-0) but never SUCCESSES, so a strap log couldn't
    /// tell a banking strap from a broken one. Reset at begin(); read by BLEManager at session end to emit
    /// #1008/#1118 PRE-STORAGE R-R census, accumulated across the session. `offered` is what the decoder
    /// handed over; `inserted` is what survived the store's ON CONFLICT key, so the gap is how much the
    /// primary key already absorbs. The per-second histogram sums per chunk, so a second split across two
    /// chunks is counted in both — a rounding artifact at chunk edges only, and the ratio below (exact
    /// sums over the exact span) is the number that decides emission-vs-ingest. Instrumentation only.
    public private(set) var sessionRrOffered = 0
    public private(set) var sessionRrInserted = 0
    public private(set) var sessionRrSumMs = 0
    public private(set) var sessionRrMinTs: Int?
    public private(set) var sessionRrMaxTs: Int?
    public private(set) var sessionRrHist = [0, 0, 0, 0]
    public private(set) var sessionRrGapHist = [0, 0, 0, 0, 0, 0, 0, 0]
    public private(set) var sessionRrFill = [0, 0, 0, 0]
    /// #2019: the light sensor's windows of this sync, how many can be put together again, and at which level (`ppgWaveformCensusLine`).
    private struct LightWindows { var all = 0, withBase = 0, saturated = 0, lowest: Int?, highest: Int? }
    private var lightWindows = LightWindows()

    /// "persisted N rows (M with motion) across K day(s)". The keys are days as the app counts them (`dayKeys`).
    public private(set) var sessionRowsPersisted = 0
    /// #42: set by `begin` when this session continues an auto-continue burst (#364) that already banked
    /// rows in an earlier session, so a trim=0xFFFFFFFF END here reads as "caught up", not "no history".
    /// Without it the fresh session's `sessionRowsPersisted` is 0 and the scary "charge to 100%" line
    /// false-fires on the empty tail of a sync that just offloaded real records.
    public private(set) var continuedAfterRows = false
    /// The strap's last wrist event on this link was WRIST_OFF when this session began. Taken once per session
    /// so the no-cursor line and BLEManager's empty-sync verdict read the same wrist state.
    public private(set) var strapOffWrist = false
    /// #57: set true the moment ANY chunk's persist (decoded rows / reject archive / raw enqueue / trim
    /// cursor) fails this session. While set, `finishChunk` must NOT ack — not even a subsequent EMPTY END,
    /// which skips the insert and would otherwise advance the strap's trim PAST the held records-carrying
    /// chunks, freeing history we never stored. The offload stalls safely (strap keeps everything past the
    /// last GOOD ack); a fresh session (`begin`) clears it. Twin of the Android guard. Exposed read-only so
    /// the client can surface a "history isn't persisting" signal in the debug export (#57).
    public private(set) var persistStalled = false

    /// Whether something of this sync is still to come from the strap, because an END was held, or the next one would be. A sync
    /// that ended so has not brought the whole history, also when the strap says that it has.
    public var holdsBack: Bool { persistStalled || hasHeld || missed || piece.hasLost || hasUntoldBlock || pendingCandidateClearance != nil }
    public private(set) var sessionMotionRows = 0
    /// #727: skin-temp samples banked this session. WHOOP 4.0 carries skin temp (and the raw SpO2 channel)
    /// ONLY in its full DSP sleep records; a strap banking HR/RR-only records reports 0 here even on a
    /// healthy-looking sync, so surfacing it makes "skin temp never appears" reports self-diagnosing.
    public private(set) var sessionSkinTempRows = 0
    public private(set) var sessionNightKeys: Set<String> = []
    public var sessionNights: Int { sessionNightKeys.count }

    /// #67 diag: the clock reference the offload ACTUALLY decoded with, captured on the first chunk of the
    /// session. Surfaces whether the stale-RTC timestamp correction (FIX #72's `correctedWall`) could even
    /// engage. `sessionUsedIdentityRef` = the strap had not answered GET_CLOCK when the first chunk decoded, so
    /// that decode fell back to an identity
    /// ref (device==wall==now) → clock offset 0 → correction OFF. On a WHOOP 4.0 whose RTC has reset, that
    /// silently stores the strap's stale (years-old) timestamps verbatim, so the night lands off the recent
    /// timeline and reads as "missed sleep". Paired with the persisted-nights DATE RANGE below, one strap
    /// log now shows both WHERE the rows landed and WHY. Reset in begin(). Log-only.
    ///
    /// #1598: read this WITH the family — it is family-agnostic on purpose (it records what the decode did),
    /// so it is `true` on EVERY 5/MG session, where identity is the correct ref rather than a fallback.
    /// `sessionClockDiagLine` is what applies that judgement; don't treat this flag alone as a fault.
    public private(set) var sessionClockDevice: Int?
    public private(set) var sessionClockWall: Int?
    public private(set) var sessionUsedIdentityRef = false
    /// #1008: 1-based chunk counter for the per-chunk `hist clock` diag line, so a strap log can be read
    /// as a trajectory across one offload. Reset per session alongside the clock ref above.
    private var chunkIndex = 0
    /// Logged once per session when the strap reports trim=0xFFFFFFFF — the "no valid flash cursor"
    /// sentinel: it has no banked history to offload (a clock/charge state, not a decode bug).
    private var loggedNoCursor = false
    /// #1754: whether THIS session saw the trim=0xFFFFFFFF "no valid flash cursor" sentinel. Exposed so
    /// the empty-offload banner can distinguish the clock/charge state (no cursor — the existing copy is
    /// correct) from a strap that has a valid, advancing flash cursor but banks no sensor records (NOT a
    /// clock problem — points at the sensor front-end or power). Read-only from outside.
    public var sawNoFlashCursor: Bool { loggedNoCursor }
    /// #773: logged once per session the first time a HISTORY_END's own timestamp is dated implausibly far
    /// in the FUTURE (a corrupt strap RTC). Distinct from #547's per-record drop tally: this fires on the
    /// chunk metadata's own clock, the earliest visible tell that the strap's RTC is bogus. Reset in begin().
    private var loggedFutureRtc = false

    /// #547: running count of historical records DROPPED this session for an implausible own-timestamp
    /// (a bad-clock strap — far-past / bogus-2027 / future-dated). Tallied across chunks and surfaced once
    /// at a session boundary so a clock-broken strap is visible in the strap log (observability only — the
    /// ingest gate already kept the garbage rows out of the DB).
    public private(set) var sessionDroppedImplausible = 0

    /// Whether this sync has said that a record named a heart rate without skin contact.
    private var loggedHeartWithoutSkin = false

    /// STRAP-052: how much of this sync became no row, and why. Everything in it is kept in the archive, apart from
    /// `.badLength`, which nothing could keep. Read it when the sync has ended; the strap log has a line for each
    /// reason by then.
    public private(set) var sessionLeftOut = LeftOut()
    /// The part of `sessionLeftOut` the strap log has already.
    private var leftOutInLog = LeftOut()

    /// Blocks, frames and new rows of this sync, for `syncAnswer`. Reset in `begin`.
    private var syncTotals = HistorySyncAnswer()

    /// What became of this sync so far. Everything in it stays until the next `begin`, so it can be asked for after
    /// the sync has ended.
    public var syncAnswer: HistorySyncAnswer {
        var answer = syncTotals
        answer.leftOut = sessionLeftOut
        answer.stalled = persistStalled
        answer.holdsBack = holdsBack
        answer.noFlashCursor = sawNoFlashCursor
        answer.nights = sessionNights
        answer.note = Backfiller.aboutHighRate(gone: highRateGoneBefore + answer.highRateGone)
        return answer
    }

    /// Adds what only the caller can see: what never became a frame (`Reassembler.leftOut`).
    public func noteLeftOut(_ other: LeftOut) { sessionLeftOut.merge(other) }

    /// One line for each reason. Called where a sync can end; the second of two such calls has nothing new to say.
    private func logLeftOut() {
        sessionLeftOut.growth(since: leftOutInLog).logLines("Backfill").forEach { log?($0) }
        leftOutInLog = sessionLeftOut
        guard syncTotals.highRate > highRateInLog else { return }
        highRateInLog = syncTotals.highRate
        log?("Backfill: \(syncTotals.highRate) high-rate record(s) of this sync are kept apart, and \(syncTotals.highRateGone) older one(s) gave way for them.")
    }
    /// How many of them the strap log has said already.
    private var highRateInLog = 0
    /// How many gave way in the syncs that this one goes on from. They are one to the user, and only the end of the last one stays on the page.
    private var highRateGoneBefore = 0

    /// What the page says when high-rate records gave way for newer ones. They are the only ones that ever do.
    public nonisolated static func aboutHighRate(gone: Int) -> String? {
        gone == 0 ? nil : "Goose keeps the newest 256 MB of this strap's raw motion and light records. \(gone) older \(gone == 1 ? "one was" : "ones were") deleted. "
            + "Your sleep, heart rate and scores do not use them."
    }

    /// #891 diagnostic: packet types this session's offload carried that the decoder has no rows for,
    /// folded across chunks. Each type is logged the FIRST time it appears — a 30k-record offload must not
    /// emit 30k lines — and the running total is what a later line can report. See
    /// `Streams.unhandledPacketTypes` for why this is not derivable from anything already logged: an
    /// unmapped type is dropped by the decoder AND excluded from the reject archive, so today it is
    /// invisible and the sync reports clean.
    public private(set) var sessionUnhandledPacketTypes: [String: Int] = [:]

    /// #520 diagnostic: `dynamic_acceleration` folded across every chunk of this session, logged once at
    /// the session boundary. Session-scoped rather than per-chunk because a chunk is an arbitrary slice of
    /// an offload — a still-fraction only means something over a whole night's worth of records.
    public private(set) var sessionDynAccel = Streams.DynAccelDiag()

    /// The trim cursor of the LAST chunk this Backfiller acked (durably persisted + confirmed to the
    /// strap). Survives across sessions on the same connection so the auto-continue gate (#364) can ask
    /// "did the offload actually advance the strap's trim this session?" — the spin-detector signal that
    /// stops it re-kicking forever when the cursor is frozen. nil until the first ack. NOT reset in
    /// `begin()` (it's a cross-session high-water mark, not a per-session tally).
    public private(set) var lastAckedTrim: UInt32?

    /// Reject frames one connection may hex-dump (#1992). Three chunks worth at the per-chunk cap:
    /// enough distinct records to triangulate field offsets (v25 was mapped from 45, spread over many
    /// logs), while leaving room in a 2000-line rolling buffer for the lines that give the dump context.
    /// The complete records are always in the reject archive.
    public static let rejectHexDumpBudget = 24

    /// #891: the dump line for the first frame of an unmapped packet type, or nil when this chunk holds
    /// no frame of that type.
    ///
    /// Pure and static so the SELECTION is pinnable: the census names a type, and this has to find the
    /// bytes that earned the name. Byte-identical to the Android line, which sources its hex from
    /// `StreamBatch.unhandledPacketSamples` because the Kotlin extractor is handed raw ByteArrays and can
    /// sample in place. Swift's extractor only sees `ParsedFrame`s whose `rawHex` is empty on the ingest
    /// fast path (`collectFields: false`, D#969), so the bytes have to be zipped back in here.
    /// Takes `typeNames` rather than the `ParsedFrame`s they came from: the selection only needs the
    /// name, and `ParsedFrame`'s memberwise init is internal to WhoopProtocol, so a StrandTests case
    /// cannot build one. A helper that cannot be called from its own test is not a testable helper.
    public static func unmappedTypeDumpLine(typeName: String, frames: [[UInt8]],
                                     typeNames: [String]) -> String? {
        guard let raw = zip(frames, typeNames).first(where: { $0.1 == typeName })?.0 else { return nil }
        let hex = raw.map { String(format: "%02x", $0) }.joined()
        var line = "Backfill: unmapped type \(typeName) first frame \(raw.count)B: \(hex)"
        // The R16 ECG layout is mapped now (#891), so say what the record HOLDS rather than only
        // carrying its bytes to someone who can map it. This dump is the one channel that reaches a
        // reporter, and 3168 characters of hex cannot answer "did my reading record anything". Counts
        // and flags only, never samples: a banked R16 is a recording of the wearer's heart.
        if let r16 = Whoop5Ecg.r16SummaryLine(raw) { line += " | \(r16)" }
        return line
    }

    /// How many reject frames this chunk may hex-dump, given what the session has already spent (#1992).
    ///
    /// The dump is the only channel carrying an unmapped layout's raw bytes to someone who can map it,
    /// and it was bounded PER CHUNK with no session budget. On the straps it exists for that defeats
    /// itself: a strap rejecting ~25 records per chunk, across many chunks and many sessions per
    /// connection, emits 8 long hex lines each time, floods the 2000-line rolling log, and evicts its own
    /// earlier dumps along with the context needed to read them.
    ///
    /// Pure, so the arithmetic is testable without a Backfiller. Kotlin twin: `hexDumpAllowance`.
    public static func hexDumpAllowance(_ rejectedCount: Int, _ budgetRemaining: Int,
                                 perChunkCap: Int = 8) -> Int {
        max(0, min(rejectedCount, perChunkCap, budgetRemaining))
    }

    /// Distinct historical layout versions logged this session. Unlike `loggedUnmappedVersions` (which
    /// only fires for layouts NOOP can't decode), this surfaces the layout on a HEALTHY sync too, so a
    /// shared strap log always reveals what the strap emits (v18/v24/v25/v26). Mirrors the Android
    /// Backfiller (PR #241, ryanbr); reset per session in `begin`.
    private var loggedLayoutVersions: Set<Int> = []

    /// SpO2 RE dump (PR #945, reimplemented): how many full-record dumps this session emitted, bounded by
    /// `Spo2ReTrace.maxSamples`. Session-scoped so the cap spans chunks; reset per session in `begin`.
    private var spo2Dumped = 0

    /// SpO2 RE dump: how many records this session dumped for each layout version, so one layout cannot
    /// spend the whole session budget. Key -1 buckets a record whose `hist_version` did not decode.
    /// Session-scoped alongside `spo2Dumped`; reset in `begin`. Twin of the Android `spo2DumpedByVersion`.
    private var spo2DumpedByVersion: [Int: Int] = [:]

    /// SpO2 RE dump: records EXAMINED this session, bounded by `Spo2ReTrace.maxExamined`. Applied here so
    /// both platforms examine the same frames and dump the same records. Twin of Android `spo2Examined`.
    private var spo2Examined = 0

    /// Durably archives the frames that became no row BEFORE the trim ack (#77 / #91, STRAP-054): the ones this
    /// version cannot read, and whole records whose time cannot be right. When they cannot be kept, `finishChunk`
    /// holds the cursor/ack so the strap re-sends. Each strap has its own archive, named by `deviceId`.
    private let archives: RawHistoryArchives?
    /// The same for a caller that keeps the frames itself: true once the bytes are safe, false when they are not.
    /// Goes when iOS has moved to `archives`. With neither, a block with such frames is held (`noArchive`).
    private let rejectedSink: ((_ frames: [[UInt8]], _ trim: UInt32, _ family: DeviceFamily) async -> Bool)?
    /// Per-chunk outcome hook (#77 family): (didDecodeSensorRows, wasConsoleOnly). Lets BLEManager
    /// tally a session so a COMPLETED-but-empty offload (all console, no sensor records) can tell the
    /// user their strap isn't banking, without false-positiving a normal caught-up sync.
    private let onChunk: ((_ decoded: Bool, _ console: Bool) -> Void)?

    /// Connection & Sync test mode (Test Centre): the cheap gate + tagged sink for the .connection
    /// diagnostic lines (offload progress / firmware layout / trim sentinel). `connectionActive` is one
    /// UserDefaults bool read; we ALWAYS check it BEFORE building any connection line, so the Backfiller
    /// pays nothing when the mode is off. `connectionLog` appends the already-built line tagged .connection.
    /// Both default inert (always-off / nil) so tests + non-prod inits get the byte-identical untraced path.
    private let connectionActive: () -> Bool
    private let connectionLog: ((String) -> Void)?
    /// UNIVERSAL clock-drift wiring (RTC cluster): banks the strap's historical record-layout version
    /// (hist_version) onto LiveState so the export assembler's universal clock-drift line is firmware-aware
    /// on EVERY export, not only in Connection mode. Called UNCONDITIONALLY (it is observability, not gated)
    /// once per distinct layout this session. Default nil (inert) so tests / non-prod inits are untouched.
    private let firmwareLayout: ((Int) -> Void)?

    public init(store: BackfillStoreWriting,
         sessionClock: GooseClock = .live(),
         deviceId: String,
         ackTrim: @escaping (_ trim: UInt32, _ endData: [UInt8]) -> Void,
         onBankedOffload: @escaping (_ counts: (hr: Int, rr: Int, events: Int, battery: Int,
                                                spo2: Int, skinTemp: Int, resp: Int,
                                                gravity: Int)) -> Void = { _ in },
         enableRawCapture: Bool = false,
         log: ((String) -> Void)? = nil,
         rejectedSink: ((_ frames: [[UInt8]], _ trim: UInt32, _ family: DeviceFamily) async -> Bool)? = nil,
         archives: RawHistoryArchives? = nil,
         onChunk: ((_ decoded: Bool, _ console: Bool) -> Void)? = nil,
         connectionActive: @escaping () -> Bool = { false },
         connectionLog: ((String) -> Void)? = nil,
         firmwareLayout: ((Int) -> Void)? = nil,
         // The opt-in HR-from-PPG sub-lag interpolation flag (Test Centre → Experimental algorithms), read at
         // decode time and threaded into the pure decoder, so the pure package never reaches for UserDefaults.
         // The app passes its switch; default OFF = byte-identical to today.
         subLagInterp: @escaping @Sendable () -> Bool = { false },
         // Tests inject their own seam.
         extract: Extractor? = nil) {
        self.store = store
        self.deviceId = deviceId
        self.sessionClock = sessionClock
        self.ackTrim = ackTrim
        self.onBankedOffload = onBankedOffload
        self.enableRawCapture = enableRawCapture
        self.log = log
        self.rejectedSink = rejectedSink
        self.archives = archives
        self.onChunk = onChunk
        self.connectionActive = connectionActive
        self.connectionLog = connectionLog
        self.firmwareLayout = firmwareLayout
        self.extract = extract
        self.subLagInterp = subLagInterp
    }

    /// Emit one Connection & Sync test-mode line iff the mode is on. The cheap `connectionActive()` gate is
    /// checked BEFORE `build()` runs, so the line string is never constructed when the mode is off (the
    /// @autoclosure defers it). Diagnostic only - it never changes the offload path.
    private func emitConnection(_ build: @autoclosure () -> String) {
        guard connectionActive(), let connectionLog else { return }
        connectionLog(build())
    }

    /// Called by BLEManager when the strap signals a historical offload is beginning.
    /// chunkOpen starts TRUE: the high-freq-sync biometric replay streams records immediately and
    /// sends one HISTORY_START then repeated HISTORY_ENDs, so we must accumulate from the outset.
    public func begin(family: DeviceFamily, continuedAfterRows: Bool = false, strapOffWrist: Bool = false,
                      linkGeneration: Int? = nil, attempt: UUID = UUID()) {
        logLeftOut()        // of a sync that nobody ended
        sessionLeftOut = LeftOut()
        leftOutInLog = LeftOut()
        highRateGoneBefore = continuedAfterRows ? highRateGoneBefore + syncTotals.highRateGone : 0
        syncTotals = HistorySyncAnswer()
        highRateInLog = 0
        self.family = family
        self.continuedAfterRows = continuedAfterRows
        self.strapOffWrist = strapOffWrist
        isBackfilling = true
        session &+= 1
        self.linkGeneration = linkGeneration ?? session
        self.attempt = attempt
        contiguous = 0
        nextSequence = 1
        persistStalled = false   // #57: fresh session starts un-stalled
        lastAckChunkRawDurable = false
        sawShortEnd = false
        hasUntoldBlock = false
        missed = false
        hasHeld = false
        strapTimes = nil    // the phone can have heard its clock again
        piece = Piece()
        lastAcceptedEnd = nil
        previousAcceptedEndForDiag = nil
        sawStartSinceLastAcceptedEnd = false
        lastCoveredReceipt = nil
        pendingCandidateClearance = nil
        freshExternalRangeForAttempt = nil
        chunk.removeAll(keepingCapacity: true)
        chunkOpen = true
        sessionRowsPersisted = 0
        sessionRrOffered = 0
        sessionRrInserted = 0
        sessionRrSumMs = 0
        sessionRrMinTs = nil
        sessionRrMaxTs = nil
        sessionRrHist = [0, 0, 0, 0]
        sessionRrGapHist = [0, 0, 0, 0, 0, 0, 0, 0]
        sessionRrFill = [0, 0, 0, 0]
        lightWindows = LightWindows()
        sessionMotionRows = 0
        sessionSkinTempRows = 0
        sessionNightKeys.removeAll(keepingCapacity: true)
        sessionClockDevice = nil          // #67: re-capture the decode clock ref for this session
        sessionClockWall = nil
        sessionUsedIdentityRef = false
        chunkIndex = 0
        loggedNoCursor = false
        loggedFutureRtc = false
        sessionDroppedImplausible = 0
        loggedHeartWithoutSkin = false
        sessionUnhandledPacketTypes = [:]   // #891: a second offload must re-log its first sighting
        sessionDynAccel = Streams.DynAccelDiag()
        loggedLayoutVersions.removeAll(keepingCapacity: true)
        spo2Dumped = 0
        spo2DumpedByVersion = [:]
        spo2Examined = 0
        // #547: an old range would refuse what the strap recorded since. It stays only when it says how old it is.
        if rangeReadUnix == nil { forgetRange() }
        readNow = nil
        keptElsewhere = 0
    }

    /// Feed one raw BLE frame into the state machine. May trigger async store operations. An empty frame says that something
    /// came just here and became no frame: `Reassembler.outOfStep` grew, or the phone could not read what came. Its block is
    /// held, unless the block turns out to have every frame that its END says.
    public func ingest(_ frame: [UInt8], origin: StrapFrameOrigin = .unknown) async {
        _ = await take(frame, origin: origin)
    }

    /// The same, and gives the answer for the block that `frame` closed. Nil for every frame that closes none.
    public func take(_ frame: [UInt8], origin: StrapFrameOrigin = .unknown) async -> HistoryBlockAnswer? {
        if pendingCandidateClearance != nil {
            pendingCandidateClearance = nil
            hasHeld = true
        }
        guard !frame.isEmpty else {
            lastCoveredReceipt = nil
            if chunkOpen { piece.hasLost = true } else { frameMissed() }
            return nil
        }
        let parsed = parseFrame(frame, family: family,
                                allowUnfamiliarHistoryWrapperRouting: isBackfilling && origin == .dataChannel)
        switch HistoryStep(parsed, family: family) {
        case .start:
            // Records can come before the START (see `begin`), and nothing says that the strap sends them again.
            // They stay in the block: a second copy meets the store's keys, but the next ack would let the strap
            // free a record that was thrown away here.
            isBackfilling = true
            chunkOpen = true
            // What was lost before a START can be a block of its own, with its END. No number says so.
            if piece.hasLost { frameMissed() }
            piece = Piece(first: chunk.count, hasMoreBefore: !chunk.isEmpty)
            lastAcceptedEnd = nil
            lastCoveredReceipt = nil
            sawStartSinceLastAcceptedEnd = true
        case .end(let unix, let trim):
            let sync = session
            var answer = await finishChunk(End(frame: frame, parsed: parsed, unix: unix, trim: trim, family: family))
            // A sync that began while this block was being stored has its own totals.
            if sync == session {
                answer.stalled = persistStalled
                syncTotals.add(answer)
            }
            return answer
        case .complete:
            // The strap can end the sync with a block open. Its rows are stored, as after a short END, and the rest
            // stays on the strap: from here on it is told nothing in this sync.
            if piece.hasLost { frameMissed() }
            if chunkOpen, !chunk.isEmpty {
                let sync = session
                if chunk.contains(where: isOnlyInHistory) { hasUntoldBlock = true }
                let answer = await finishChunk(nil)
                guard sync == session else { return nil }
                if !answer.found.isEmpty { syncTotals.add(answer) }
            }
            logLeftOut()
            isBackfilling = false
            lastCoveredReceipt = nil
            chunk.removeAll(keepingCapacity: true)
            piece = Piece()
            chunkOpen = false
        case .record:
            // Live-channel (.eventChannel / 04) intact type-48 events are never part of the historical offload
            // stream: record their normalized key for cross-channel duplicate detection without entering `chunk`,
            // `rawBatches`, `actualAll`, or `verifiedActual`. Damaged frames on 04 still enter `chunk` so damage
            // markers are never dropped.
            if origin == .eventChannel, StrapFrameCount.isEvent(frame, family: family),
               verifyFrame(frame, family: family).ok {
                if chunkOpen {
                    piece.liveChannelEventKeys.insert(StrapFrameCount.eventKey(of: frame, family: family))
                }
                return nil
            }
            lastCoveredReceipt = nil
            if chunkOpen {
                chunk.append(frame)
                piece.recordOrigin(origin, for: frame)
            } else {
                frameMissed()
            }
        }
        return nil
    }

    /// Whether nothing else brings `frame`. An event of a sync goes the live way as well, and debug text holds no reading. The type
    /// of a damaged frame is not to be trusted.
    private func isOnlyInHistory(_ frame: [UInt8]) -> Bool {
        let kind = family == .whoop5 ? 8 : 4
        return frame.count <= kind || (frame[kind] != 48 && frame[kind] != 50) || !verifyFrame(frame, family: family).ok
    }

    /// Something the strap sent in this sync is nowhere but on the strap, and nobody can say of which block it is. The next END
    /// is held, and with it every later one, so the next sync brings it again (`StrapFrameCount`). A caller that knows where in
    /// the row of frames it was hands over an empty frame there instead (`take`).
    public func frameMissed() {
        missed = true
        lastCoveredReceipt = nil
        pendingCandidateClearance = nil
    }

    /// What the strap said when it closed a block.
    private struct End {
        let unix: UInt32?
        let subsec: UInt16?
        let trim: UInt32?
        let data: [UInt8]?
        let frames: Int?
        let trailingPad: [UInt8]?
        let frameLength: Int
        let metaSubtype: UInt8?
        let packetType: UInt8?
        let headerRouting: UInt16?
        let intact: Bool

        init(frame: [UInt8], parsed: ParsedFrame, unix: UInt32?, trim: UInt32?, family: DeviceFamily) {
            let payloadLimit = max(0, frame.count - 4)
            let subsecOff = family == .whoop5 ? 15 : 11
            let padStart = family == .whoop5 ? 29 : 25
            let metaOff = family == .whoop5 ? 10 : 6
            let typeOff = family == .whoop5 ? 8 : 4
            self.unix = unix
            self.subsec = subsecOff + 2 <= payloadLimit
                ? (UInt16(frame[subsecOff]) | (UInt16(frame[subsecOff + 1]) << 8))
                : nil
            self.trim = trim
            self.data = Backfiller.endData(from: frame, family: family)
            self.frames = StrapFrameCount.said(in: frame, family: family)
            self.trailingPad = padStart <= payloadLimit ? Array(frame[padStart..<payloadLimit]) : nil
            self.frameLength = frame.count
            self.metaSubtype = metaOff < payloadLimit ? frame[metaOff] : nil
            self.packetType = typeOff < payloadLimit ? frame[typeOff] : nil
            self.headerRouting = (family == .whoop5 && frame.count >= 6)
                ? (UInt16(frame[4]) | (UInt16(frame[5]) << 8))
                : nil
            self.intact = parsed.ok && parsed.crcOK != false && verifyFrame(frame, family: family).ok
        }

        /// Whether the strap says the exact same previously accepted END once more (excluding outer transport seq).
        /// Requires matching 8-byte trim token, cursor, seconds, subseconds, and declared wire frame count.
        /// Never waives a changed count, changed seconds/subseconds, or unaccepted END.
        func isIdentical(to other: End?) -> Bool {
            guard let other, data != nil, data == other.data else { return false }
            return trim == other.trim && unix == other.unix && subsec == other.subsec && frames == other.frames
        }

        /// True iff this END matches `prior` on every semantic byte and shape/padding field except outer
        /// transport sequence and valid non-sentinel clock fields (`unix` and/or `subsec`), and at least
        /// one valid clock field actually changed.
        func isClockOnlyChange(from prior: End) -> Bool {
            guard intact, prior.intact else { return false }
            guard let data, data.count == 8, data == prior.data else { return false }
            guard let trim, trim == prior.trim, StrapFrameCount.trimCursor(in: data) != nil else { return false }
            guard let frames, frames > 0, frames == prior.frames else { return false }
            guard let unix, let priorUnix = prior.unix,
                  StrapFrameCount.validClock(unix) != nil,
                  StrapFrameCount.validClock(priorUnix) != nil else { return false }
            guard let subsec, let priorSubsec = prior.subsec,
                  subsec != UInt16.max, priorSubsec != UInt16.max else { return false }
            guard metaSubtype == 2, prior.metaSubtype == 2 else { return false }
            guard packetType == prior.packetType,
                  headerRouting == prior.headerRouting,
                  frameLength == prior.frameLength,
                  trailingPad != nil, trailingPad == prior.trailingPad else { return false }
            return unix != priorUnix || subsec != priorSubsec
        }
    }

    private func makeCoveredReceiptState(receipt: HistoryBlockReceipt, end: End?, frames: [[UInt8]]) -> CoveredReceiptState? {
        guard family == .whoop5,
              !frames.isEmpty,
              let end,
              end.intact,
              let data = end.data, data.count == 8,
              let trimPage = StrapFrameCount.trimCursor(in: data),
              let declared = end.frames, declared > 0,
              let unix = end.unix, StrapFrameCount.validClock(unix) != nil,
              let subsec = end.subsec, StrapFrameCount.validSubsec(subsec) != nil,
              end.metaSubtype == 2,
              end.trailingPad != nil,
              receipt.revision > 0,
              receipt.digest.count == 64,
              // Blocker 2: mandatory fresh correlated ring range from Attempt 1 (never link cache, never nil).
              let priorRange = freshExternalRangeForAttempt,
              trimPage < priorRange.capacity,
              priorRange.backlog < priorRange.capacity else {
            return nil
        }
        return CoveredReceiptState(
            receipt: receipt,
            family: family,
            end: end,
            priorRange: priorRange,
            hostSubmitted: false
        )
    }

    /// The two numbers of one END, for the strap log.
    private func countLine(_ end: End, came: Set<[UInt8]>) -> String {
        let said = end.frames.map { "says \($0)" } ?? "says no number"
        let all = keptElsewhere.map { "\(came.count + $0)" } ?? "at least \(came.count)"
        let records = came.filter { StrapFrameCount.isRecord($0, family: family) }.count
        return "Frames: END \(said), \(all) came. The core has \(records) record(s) and \(came.count - records) other(s)."
    }

    /// The verbatim 8-byte trim token in a verified HISTORY_END, excluding the CRC32 trailer.
    /// The token starts at byte 17 on WHOOP 4 and byte 21 on WHOOP 5.
    public nonisolated static func endData(from frame: [UInt8], family: DeviceFamily) -> [UInt8]? {
        let start = family == .whoop5 ? 21 : 17
        guard frame.count - 4 >= start + 8 else { return nil }
        return Array(frame[start..<(start + 8)])
    }

    /// Pure per-chunk persistence tally (#150). `rows` = biometric rows actually inserted (HR, R-R, SpO2,
    /// skin-temp, resp, gravity — battery/events are housekeeping, not biometric history). `motion` =
    /// gravity rows (the sleep-critical signal). `nights` = the days the chunk's records fall on (`dayKeys`).
    /// Summed across a session by finishChunk to drive the success summary line.
    public nonisolated static func chunkTally(
        counts: (hr: Int, rr: Int, events: Int, battery: Int, spo2: Int, skinTemp: Int, resp: Int, gravity: Int),
        timestamps: [Int]
    ) -> (rows: Int, motion: Int, nights: Set<String>) {
        let rows = counts.hr + counts.rr + counts.spo2 + counts.skinTemp + counts.resp + counts.gravity
        return (rows, counts.gravity, dayKeys(timestamps))
    }

    /// The days these seconds belong to, as `LogicalDay` has them: local, from 04:00 to 04:00. A day begins on a quarter
    /// of an hour in every time zone, so one second of each quarter says it for all of them.
    nonisolated static func dayKeys(_ timestamps: [Int]) -> Set<String> {
        Set(Set(timestamps.map { $0 / 900 }).map { LogicalDay.key(Date(timeIntervalSince1970: Double($0 * 900))) })
    }

    /// How many of those days lie between two moments; never below 0.
    nonisolated static func days(from earlier: Int, to later: Int) -> Int {
        func day(_ unix: Int) -> CivilDate? { CivilDate(iso: LogicalDay.key(Date(timeIntervalSince1970: Double(unix)))) }
        guard let from = day(earlier), let to = day(later) else { return 0 }
        return max(0, from.days(to: to))
    }

    /// The one-line session success summary (#150) — the success-side log that never existed. Returns nil
    /// when nothing persisted (so a console-only / caught-up session stays quiet and the existing
    /// empty-banking diagnostics speak instead).
    public nonisolated static func sessionSummaryLine(rows: Int, motion: Int, skinTemp: Int, nights: Int) -> String? {
        guard rows > 0 else { return nil }
        return "Backfill: session persisted \(rows) rows (\(motion) with motion, \(skinTemp) skin-temp) across \(nights) day(s)."
    }

    /// #1008/#1118: the session's PRE-STORAGE R-R census. `ratio` is beat-time per second of wall time
    /// over the whole session — above 1.0 is physically impossible, and because it is measured on what the
    /// DECODER produced it separates an emission/decode defect (ratio already high here) from an ingest
    /// one (ratio ~1 here while the stored night still reads high). nil when the session banked no R-R.
    public func sessionRrEmissionLine() -> String? {
        guard sessionRrOffered > 0, let lo = sessionRrMinTs, let hi = sessionRrMaxTs else { return nil }
        let span = max(hi - lo + 1, 1)
        let ratio = Double(sessionRrSumMs) / 1000.0 / Double(span)
        let r = RrEmissionStats.Result(secondsWithRr: sessionRrHist.reduce(0, +),
                                       intervals: sessionRrOffered, sumRrMs: sessionRrSumMs,
                                       spanSec: span, ratio: ratio, perSecond: sessionRrHist,
                                       gapHist: sessionRrGapHist, fill: sessionRrFill)
        return RrEmissionStats.logLine(path: "historical", offered: sessionRrOffered,
                                       inserted: sessionRrInserted, r)
    }

    /// #67 diag: the persisted-nights DATE RANGE plus the offload's effective clock state — the two facts
    /// the summary above omits. `nightKeys` are the days of `dayKeys`; the first and the last are the day(s) the
    /// rows LANDED on. When those days sit years in the past while the clock ref reads ~now (an identity
    /// fallback, or an in-sync ref on a strap that banked stale), the night is misdated off the recent
    /// timeline — the "missed sleep" signature (#67). Returns nil when nothing landed. Log-only, pure.
    public nonisolated static func sessionClockDiagLine(nightKeys: Set<String>,
                                                 device: Int?, wall: Int?, usedIdentityRef: Bool,
                                                 family: DeviceFamily) -> String? {
        guard let lo = nightKeys.min(), let hi = nightKeys.max() else { return nil }
        let range = lo == hi ? lo : "\(lo)…\(hi)"
        var line = "Backfill: rows landed on \(range)"
        if let device, let wall {
            let offset = wall - device
            let days = offset / 86_400
            if usedIdentityRef && family == .whoop5 {
                // #1598: identity is the DESIGNED ref for a 5/MG — its records carry real-unix seconds, so
                // offset 0 is correct and there is nothing to correct FOR. Labelling it "IDENTITY fallback"
                // made every healthy 5/MG log look like the #700 misdating bug.
                line += " · clock ref: identity - correct for 5/MG (records carry real-unix timestamps, no correlation needed)"
            } else if usedIdentityRef {
                line += " · clock ref: IDENTITY fallback (no clock correlation at decode) - stale-record correction OFF"
            } else if abs(offset) > 86_400 {
                line += " · strap clock \(days >= 0 ? "\(days)d behind" : "\(-days)d ahead") wall - correction engaged"
            } else {
                line += " · clock ref in sync"
            }
        }
        return line
    }

    /// What the strap log says about a whole sync once it is over: what was new in the store, the beats as they came, the days the rows
    /// landed on and the clock they were read by, the light sensor's windows, and how much the wearer moved.
    public func linesAtEnd() -> [String] {
        var lines: [String?] = []
        if let summary = Backfiller.sessionSummaryLine(rows: sessionRowsPersisted, motion: sessionMotionRows,
                                                       skinTemp: sessionSkinTempRows, nights: sessionNights) {
            lines = [summary, sessionRrEmissionLine(),
                     Backfiller.sessionClockDiagLine(nightKeys: sessionNightKeys, device: sessionClockDevice, wall: sessionClockWall,
                                                     usedIdentityRef: sessionUsedIdentityRef, family: family),
                     ppgWaveformCensusLine(windows: lightWindows.all, withBase: lightWindows.withBase,
                                           saturatedWindows: lightWindows.saturated, baseMin: lightWindows.lowest,
                                           baseMax: lightWindows.highest)]
        }
        lines.append(sessionDynAccel.logLine(threshold: dynAccelStillThresholdG))
        return lines.compactMap { $0 }
    }

    /// For a strap that handed over nothing, several times in a row: what the page says, and a line for the strap log when the strap's
    /// newest record is old. `newestUnix` is what the strap says its newest record is, nil when it did not say.
    public nonisolated static func aboutNothing(newestUnix: Int?, noFlashCursor: Bool, now: Int) -> (text: String, line: String?) {
        if let newestUnix, isStaleNewestRecord(newestUnix: newestUnix, wallNowUnix: now) {
            return (staleRecordBanner(newestUnix: newestUnix, wallNowUnix: now), staleRecordLine(newestUnix: newestUnix, wallNowUnix: now))
        }
        return (noFlashCursor ? noFlashCursorBanner : noSensorRecordsBanner, nil)
    }

    /// The trim=0xFFFFFFFF sentinel line (#783). 0xFFFFFFFF means two different things depending on whether
    /// THIS run already banked rows. On the first end of a fresh offload it's the "no valid flash cursor"
    /// state (no banked history, a clock/charge problem). But the #364 auto-continuation re-kicks
    /// SEND_HISTORICAL after a run that DID persist rows, and the next end then carries 0xFFFFFFFF to mean
    /// "caught up, nothing left past the last trim", NOT "no history". Emitting the alarming "fully charge
    /// it" line there falsely scared users whose strap had just synced fine. So pick by `rowsPersisted`:
    /// > 0 gives a neutral caught-up line; 0 gives the genuine no-history guidance. Pure so a fixture pins both.
    ///
    /// With no rows and a strap whose last wrist event was WRIST_OFF, the empty offload is not read as a
    /// clock/charge state: the line states the wrist fact and leaves out the charge advice.
    public nonisolated static func noCursorLine(rowsPersisted: Int, continuedAfterRows: Bool = false,
                                                strapOffWrist: Bool = false) -> String {
        if rowsPersisted > 0 {
            return "Backfill: reached the end of available history (trim=0xFFFFFFFF) - caught up after persisting \(rowsPersisted) row(s) this run. Nothing more to offload."
        }
        // #42: the empty tail of an auto-continue burst (#364) that banked rows in an EARLIER session. The
        // strap synced fine — this pass just confirms we're caught up — so DON'T false-alarm "no banked
        // history / charge to 100%".
        if continuedAfterRows {
            return "Backfill: reached the end of available history (trim=0xFFFFFFFF) - caught up; the strap handed over its banked history earlier this sync. Nothing more to offload."
        }
        if strapOffWrist {
            return "Backfill: no history to offload (trim=0xFFFFFFFF) and the strap's last wrist event was WRIST_OFF - an off-wrist strap may have nothing new to bank, so this is not read as a clock or charge state."
        }
        return "Backfill: strap reported no flash cursor (trim=0xFFFFFFFF) - it has no banked history to offload. This is a clock/charge state on the strap, not a decode problem; fully charge it and reconnect so it starts banking."
    }

    /// #773: how far ahead of the wall clock a HISTORY_END's own timestamp may sit before we call the strap
    /// RTC corrupt. The strap RTC and the phone normally agree within seconds; a genuine offload is always
    /// dated in the PAST (it's banked history). A timestamp dated days into the FUTURE can only be a corrupt
    /// strap clock. Generous (1 day) so ordinary skew or a timezone confusion never trips it.
    public nonisolated static let futureRtcToleranceSeconds = 86_400

    /// #773: is this HISTORY_END timestamp an implausible FUTURE date (a corrupt strap RTC)? `endUnix` and
    /// `wallNowUnix` are unix seconds in the same wall domain. Pure so a fixture pins the boundary.
    public nonisolated static func isCorruptFutureRtc(endUnix: Int, wallNowUnix: Int) -> Bool {
        endUnix > wallNowUnix + futureRtcToleranceSeconds
    }

    /// #773: the recovery-hint line for a corrupt future-dated strap RTC. Names the cause plainly (the
    /// strap's clock, not a NOOP bug) and gives the fix (charge + reconnect re-syncs the RTC). Byte-identical
    /// to the Android twin. No em-dash (project rule).
    public nonisolated static func futureRtcLine(endUnix: Int, wallNowUnix: Int) -> String {
        let aheadDays = max(0, (endUnix - wallNowUnix)) / 86_400
        return "Backfill: the strap reported a record dated about \(aheadDays) day(s) in the FUTURE - its clock (RTC) is corrupt, not a NOOP problem. Those records can't be filed onto the right day. Fully charge the strap to 100% and reconnect so it re-syncs its clock; if it persists, forget and re-pair the strap."
    }

    /// #1683: how far BEHIND the wall clock the strap's newest stored record may sit before a sync that
    /// banked nothing is worth explaining. Two days, not one: a strap left off-wrist overnight is ordinary,
    /// and this line only ever accompanies a completed offload that banked nothing anyway.
    public nonisolated static let staleRecordToleranceSeconds = 2 * 86_400

    /// Is the strap's newest stored record far enough in the past to be worth naming? A nil or
    /// non-positive value is not a date and never qualifies.
    public nonisolated static func isStaleNewestRecord(newestUnix: Int?, wallNowUnix: Int) -> Bool {
        guard let newestUnix, newestUnix > 0 else { return false }
        return newestUnix <= wallNowUnix - staleRecordToleranceSeconds
    }

    /// #1683: the counterpart `futureRtcLine` never had. A strap that stopped banking weeks ago and one
    /// that is simply caught up produce the SAME "banked no sensor history" line today, so neither the user
    /// nor anyone reading their log can tell them apart. #1541 stayed open and vague for exactly that
    /// reason.
    ///
    /// Deliberately states the FACT and lets the condition carry the interpretation. A newest record two
    /// weeks old means the strap stopped recording IF it was being worn; if it sat in a drawer, the same
    /// number is unremarkable. Asserting a corrupt RTC here would claim more than the data supports, which
    /// is how this area has misled people before.
    ///
    /// Byte-identical to the Android twin. No em-dash (project rule).
    public nonisolated static func staleRecordLine(newestUnix: Int, wallNowUnix: Int) -> String {
        let ageDays = days(from: newestUnix, to: wallNowUnix)
        return "Backfill: this sync banked nothing and the strap's newest stored record is about \(ageDays) day(s) old. If you have worn it since then, it has stopped saving history to its flash. Charging alone may not be enough: charge to 100% and reconnect, then use Restart strap in Devices, and if that does not help forget and re-pair. If the official WHOOP app is also missing these days, the strap is the cause and not NOOP."
    }


    /// #1683: the same for the message the user READS: how old the newest record says it is, and both things that can
    /// mean. It does not say that the strap was synced, because a look without acknowledgement ends here as well, and it
    /// names no cause, because a wrong clock and a strap that stopped saving look the same from here.
    ///
    /// The text both phones show. No em-dash (project rule).
    public nonisolated static func staleRecordBanner(newestUnix: Int, wallNowUnix: Int) -> String {
        let ageDays = days(from: newestUnix, to: wallNowUnix)
        return "Your strap handed over no stored history. By its own clock, its newest saved record is \(ageDays) days old. If you have worn it since, either its clock is wrong or it has stopped saving. Charge it to 100% and reconnect. If that does not help, use Restart strap in Devices."
    }

    /// #1754: the banner for an empty offload whose flash cursor is VALID and ADVANCING — the strap is
    /// writing pages but banking no sensor records, so the clock/charge advice does not apply. The
    /// cause points at the sensor front-end or power state, not the RTC. The text both phones show. It does not say that the strap was
    /// synced, because a look without acknowledgement ends here as well. No em-dash (project rule).
    public nonisolated static let noSensorRecordsBanner =
        "Your strap handed over no sensor records, only its diagnostic output. Its flash cursor is valid and advancing, so this is not a clock problem; it points at the sensor front-end or power state. If this persists across reconnects, please share a strap log so the cause can be identified."

    /// #1754: the banner for an empty offload whose flash cursor is the 0xFFFFFFFF sentinel — the strap
    /// has no banked history at all, the clock/charge advice IS correct. Kept as a constant so the two
    /// banners stay side by side and the caller's branch reads as a choice between two named states.
    public nonisolated static let noFlashCursorBanner =
        "Your strap had no stored history to hand over, only its diagnostic output. This usually means its clock has lost sync, so it isn't saving data to flash. Fully charge it to 100%, then reconnect, and it should start banking again."

    /// Commit one HISTORY_END chunk through decoded rows, original frames, pending receipt, trim cursor and ACK.
    /// Early-returns on any throw to preserve the safe-trim invariant.
    ///
    /// CRITICAL: high-freq-sync sends ONE HISTORY_START then REPEATED HISTORY_ENDs (a chunk-close
    /// every ~50 records). So we must ack EVERY end and keep accumulating afterwards — NOT close
    /// the chunk after the first. We snapshot+clear the accumulated frames but leave `chunkOpen`
    /// TRUE so the records following this END become the next chunk. An END with no accumulated
    /// records is still acked (it advances the strap's trim) — that's how the offload progresses.
    /// `end.data` is the 8-byte `end_data` the ack requires. `end` is nil for a block that the strap left open.
    ///
    /// Every way out says what became of the block. The bytes that tell the strap are in the answer at the last one
    /// only, behind the cursor.
    private func finishChunk(_ end: End?) async -> HistoryBlockAnswer {
        let unix = end?.unix, cursor = end?.trim, endData = end?.data
        if endData == nil {
            sawShortEnd = true
            if end != nil { hasUntoldBlock = true }
        }
        let trim = cursor.map(String.init) ?? "unknown"
        let blockNow = readNow ?? Int(sessionClock.snapshot().epochSeconds)
        let token = session, source = deviceId, owner = attempt, sequence = nextSequence
        nextSequence += 1
        var found = HistoryFindings()
        found.frames = chunk.count
        func held(_ reason: HistoryHeldReason) -> HistoryBlockAnswer { HistoryBlockAnswer(.held(because: reason), found) }

        // The idle timeout or HISTORY_COMPLETE closed this block and threw away what had come of it. Its END
        // can still arrive. Acking that would free records that were never stored.
        guard chunkOpen else {
            if let end { log?(countLine(end, came: [])) }
            log?("Backfill: a HISTORY_END came for a block that was already closed (trim=\(trim)) — NOT acking, so the strap sends it again.")
            return held(.blockClosed)
        }

        // Count waiving applies STRICTLY to an identical repeat of a previously accepted END with no
        // historical, DATA-channel, or damaged frames arriving in between (an unrelated live event on 04
        // never enters `chunk`, and legacy origin-less live events stay exempted).
        let isRepeated = !hasHeld && !persistStalled && !sawShortEnd && !missed && !piece.hasLost
            && end?.isIdentical(to: lastAcceptedEnd) == true
            && !chunk.contains {
                !StrapFrameCount.isEvent($0, family: family)
                    || !verifyFrame($0, family: family).ok
                    || piece.frameOrigins[$0] == .dataChannel
            }
        let came = Set(chunk[piece.first...])
        if let end { log?((isRepeated ? "Frames: the same END again. " : "") + countLine(end, came: came)) }

        // A restore replaced the database under this process. Whatever the insert below would report, the rows
        // cannot reach the restored store, so acking would let the strap trim history nobody kept. Hold the ack
        // like a persist failure; the relaunched process is offered the same chunks again.
        if storeReplaced() {
            if !persistStalled {
                log?("Backfill: the database was replaced by a restore — NOT acking trim=\(trim); quit and reopen NOOP so the strap re-sends this history.")
            }
            persistStalled = true
            chunk.removeAll(keepingCapacity: true)
            piece = Piece()
            return held(.storeReplaced)
        }

        // #773: corrupt future-RTC detection. A HISTORY_END carries the strap's own clock; a genuine offload
        // is always PAST-dated (it's banked history), so an end dated days into the future can only be a
        // corrupt strap RTC. Surface it ONCE per session with a recovery hint so the cause (the strap clock,
        // not a NOOP bug) is named and the fix (charge + reconnect re-syncs the RTC) is given. Observability
        // only - the ack still proceeds and the #547 ingest gate already keeps the bad-dated rows out of the
        // DB. The 0xFFFFFFFF sentinel above is a different state (it isn't a real date), so skip it here.
        if let unix, cursor != 0xFFFFFFFF, !loggedFutureRtc {
            let wallNow = blockNow
            if Backfiller.isCorruptFutureRtc(endUnix: Int(unix), wallNowUnix: wallNow) {
                loggedFutureRtc = true
                log?(Backfiller.futureRtcLine(endUnix: Int(unix), wallNowUnix: wallNow))
            }
        }

        let frames = chunk, piece = self.piece
        chunk.removeAll(keepingCapacity: true)   // next records accumulate into the next chunk
        self.piece = Piece()
        var broken = Set<[UInt8]>()
        var rawBatchConfirmed = frames.isEmpty
        lastAckChunkRawDurable = false

        if !frames.isEmpty {
            // type-47 HISTORICAL_DATA carries its OWN real-unix timestamp, and it is moved only when the strap has
            // said that its clock is more than a day off. When it has not said (GET_CLOCK silent) both halves of the
            // ref are the phone's: nothing moves, and we can persist + ack all the same.
            let times = await timesOfThisStrap()
            if outlived(token, trim: trim, stored: false) { return held(.syncOver) }
            let phoneNow = blockNow
            let kept = times.latest.flatMap { phoneNow - $0.wall < 86_400 ? ClockRef(device: $0.device, wall: $0.wall) : nil }
            let ref = clockRef.flatMap { $0.source == .strapAnswer ? $0 : nil } ?? kept ?? clockRef?.forDating
                ?? .unread(at: phoneNow)
            let isClockRead = ref.source == .strapAnswer
            // #67 diag: remember the ref (and whether it was the identity fallback) for the session summary,
            // so a strap log shows whether stale-RTC correction could engage. Captured on the first chunk.
            if sessionClockDevice == nil {
                sessionClockDevice = ref.device
                sessionClockWall = ref.wall
                sessionUsedIdentityRef = !isClockRead
            }
            // PERF (2026-07-03): the heavy decode — parseFrame ×N, extractHistoricalStreams, and the
            // reject-classifier's SECOND full parse — runs OFF the main actor so a long history offload no
            // longer freezes the UI (was ~54K parseFrame calls on main for a 27K-row import). Pure functions
            // only; every @Published write, the store insert, and the ack/cursor sequence below stay on the
            // main actor in the SAME order, so the persist→archive→cursor→ack trim-safety is untouched.
            let fam = family
            let origins = piece.frameOrigins
            let oldest = sessionOldestUnix, newest = sessionNewestUnix, rangeRead = rangeReadUnix, now = blockNow
            let extractFn = extract, lag = subLagInterp
            let d = await Task.detached(priority: .utility) {
                HistoryBlock(frames, family: fam, clock: ref, oldestUnix: oldest, newestUnix: newest,
                             rangeReadUnix: rangeRead, nowUnix: now, strapTimes: times, subLagInterp: lag(), extract: extractFn,
                             frameOrigins: origins)
            }.value
            found.readRows = d.readRows
            found.layouts = d.layouts
            found.firstLayout = d.firstLayout
            found.oldestSec = d.span?.lowerBound
            found.newestSec = d.span?.upperBound
            if outlived(token, trim: trim, stored: false) { return held(.syncOver) }
            let parsed = d.parsed
            // #1008: per-chunk clock basis + R-R packing. The session summary logs only the FIRST chunk's
            // correlation, which cannot show the offset moving across a long offload nor separate "the same
            // beats arrived twice" from "one record stamped 8 intervals on one second". Log-only.
            chunkIndex += 1
            if let l = ChunkClockDiag.line(chunk: chunkIndex,
                                           deviceClockRef: ref.device,
                                           wallClockRef: ref.wall,
                                           rrTimestamps: d.decoded.rr.map(\.ts)) {
                log?(l)
            }
            // Observability (PR #241): log which layout this strap emits on a HEALTHY sync too — the
            // unmapped-version path below only fires for layouts NOOP can't decode, so a normal log
            // never revealed v18/v24/v25/v26. Once per distinct layout this session, whichever place it has in its block.
            let layouts = parsed.compactMap { $0.parsed["hist_version"]?.intValue }
            for v in Set(layouts).sorted() where loggedLayoutVersions.insert(v).inserted {
                log?("Backfill: historical records use layout v\(v)")
                // UNIVERSAL clock-drift: bank the layout so the export's universal clock-drift line is
                // firmware-aware on every export (not only Connection mode). Unconditional observability.
                if v == layouts.first { firmwareLayout?(v) }
                // Connection test mode: the firmware layout as a compact tagged line. Gated zero-cost.
                //
                // "Decodable" is asked of `historicalLayoutSupport`, the same function the #1992 line
                // below uses, rather than of a second field list. It used to be that field list, and
                // #2847 made the two contradict each other: a layout can now decode into its own stream
                // while carrying none of the three named signals, so the line would print
                // "UNMAPPED (no motion/HR decoded)" for v16 while the line below reported that NOOP
                // decodes and stores it. One function means they cannot disagree again.
                emitConnection({
                    let carries = parsed.contains {
                        $0.parsed["hist_version"]?.intValue == v
                            && ($0.parsed["heart_rate"] != nil || $0.parsed["gravity_x"] != nil
                                || $0.parsed["ppg_waveform"] != nil)
                    }
                    let support = historicalLayoutSupport(version: v, family: family,
                                                          hasHeartRate: carries, hasGravity: false,
                                                          hasPpgWaveform: false)
                    return ConnectionTrace.firmwareLine(version: v, decodable: support != .unmapped)
                }())
            }
            // SpO2 RE dump (PR #945, reimplemented): while the Connection test mode is on, dump a few FULL
            // historical records + their mapped raw SpO2 channels so an offline pass can tell whether the
            // strap banks a COMPUTED SpO2 (a byte tracking the WHOOP app's nightly %) vs only the raw
            // red/IR ADC we already decode. Log-only and bounded per session across chunks (`spo2Dumped`,
            // reset in begin); zero-cost when the mode is off (one Bool short-circuit). Only genuine
            // historical records (a decoded `unix`) spend the sample budget - the strap's type-50 console
            // frames carry no record bytes to correlate. Records dump whether or not they carry SpO2
            // channels, so "nothing banked" is provable too. Never a user-facing number (never-fabricate;
            // the #194 lesson). Twin of the Android Backfiller emit.
            if spo2Dumped < Spo2ReTrace.maxSamples, spo2Examined < Spo2ReTrace.maxExamined,
               connectionActive(), let connectionLog {
                for (raw, p) in zip(d.frames, parsed) where spo2Dumped < Spo2ReTrace.maxSamples {
                    if spo2Examined >= Spo2ReTrace.maxExamined { break }
                    spo2Examined += 1
                    guard let unix = p.parsed["unix"]?.intValue else { continue }
                    // Stratify by layout: without this the first chunk's dominant layout eats the whole
                    // budget and the rare, still-unmapped one never gets a frame. See `maxPerVersion`.
                    let ver = p.parsed["hist_version"]?.intValue ?? -1
                    let dumpedForVer = spo2DumpedByVersion[ver] ?? 0
                    if dumpedForVer >= Spo2ReTrace.maxPerVersion { continue }
                    connectionLog(Spo2ReTrace.recordLine(
                        frame: raw,
                        version: p.parsed["hist_version"]?.intValue,
                        unix: unix,
                        red: p.parsed["spo2_red"]?.intValue,
                        ir: p.parsed["spo2_ir"]?.intValue,
                        skinRaw: p.parsed["skin_temp_raw"]?.intValue))
                    spo2DumpedByVersion[ver] = dumpedForVer + 1
                    spo2Dumped += 1
                }
            }
            // Diagnostic (#1992, was #30): a historical record whose firmware version we have no field map
            // for bails out of decode entirely — no HR, no R-R, no GRAVITY — so sleep (which is gravity/
            // motion-driven) can never be computed from it, even though the offload "completes". Surface
            // each unmapped version once so the user's strap log reveals what their firmware emits.
            //
            // TWO facts, not one (#1992). Whether the layout decodes is asked of the 5/MG dispatch table;
            // whether the record carries anything scoreable stays the field test. The single old line said
            // "doesn't decode yet" for both, which was wrong for v20 — and simply suppressing it there
            // would have dropped the half that IS true, leaving a user with unstaged nights and nothing
            // in the log saying why. See `historicalLayoutSupport` and its tests.
            //
            // Asked of the LAYOUT, not of one record. The conclusion is about a firmware layout, so it is
            // taken over every record of that version in the chunk: a layout counts as carrying a signal
            // when ANY of its records did. Judging it on whichever record happened to come first would let
            // one thin or off-wrist v18 record condemn v18 for the rest of the session — the old form had
            // that same hole, and it is worse now that the verdict names a specific reason.
            var signalByVersion: [Int: Bool] = [:]
            for p in parsed {
                guard let v = p.parsed["hist_version"]?.intValue else { continue }
                let carries = p.parsed["heart_rate"] != nil
                    || p.parsed["gravity_x"] != nil
                    || p.parsed["ppg_waveform"] != nil
                signalByVersion[v] = (signalByVersion[v] ?? false) || carries
            }
            for (v, carriesSignal) in signalByVersion.sorted(by: { $0.key < $1.key }) {
                guard !loggedUnmappedVersions.contains(v) else { continue }
                let support = historicalLayoutSupport(
                    version: v, family: family,
                    hasHeartRate: carriesSignal, hasGravity: false, hasPpgWaveform: false)
                guard support != .supported else { continue }
                loggedUnmappedVersions.insert(v)
                switch support {
                case .unmapped:
                    log?("Historical records use firmware layout v\(v), which NOOP doesn't decode yet: those records carry no heart rate or motion, so any night made only of them can't be staged from the strap. A strap emitting a mix of layouts still stages the nights it can. Please report this (issue #1992).")
                case .decodesWithoutNamedSignal:
                    log?("Historical records use firmware layout v\(v). NOOP decodes it, but these records carry no per-second heart rate and no motion (they hold raw sensor channels nothing scores yet), so any night made only of them can't be staged from the strap. A strap emitting a mix of layouts still stages the nights it can. Please report this (issue #1992).")
                case .decodesIntoItsOwnStream:
                    // No "please report this". The layout decodes, its payload is stored whole, and
                    // nothing is scored from it on purpose, so there is no defect to report and the
                    // #1992 line would be asking for a report about working software.
                    log?("Historical records use firmware layout v\(v): a flash-banked ECG reading. NOOP stores these records whole and reads nothing from them (issue #752) - no rhythm interpretation, no alerts. Nothing is missing and nothing needs reporting.")
                case .supported:
                    break
                }
            }
            let decoded = d.decoded
            // #520: accumulate the motion-magnitude diagnostic across the session; logged once at the
            // session boundary by BLEManager, never per chunk. Merge logic lives in WhoopProtocol so it is
            // covered by swift-packages CI — this app-target file is not.
            sessionDynAccel.merge(decoded.dynAccel)
            // #547: surface a bad-clock strap. extractHistoricalStreams DROPPED any record whose own unix
            // timestamp was implausible (far-past / bogus-2027 / future-dated) before it could pollute the
            // DB. Log it (once it's accrued at least one this session, on the first chunk that sees it) so
            // the user's strap log explains why a clock-broken strap banks fewer rows than expected — this
            // is the strap's clock, not a NOOP decode bug. Observability only; the gate already did the work.
            if decoded.droppedImplausible > 0 {
                let wasZero = sessionDroppedImplausible == 0
                sessionDroppedImplausible += decoded.droppedImplausible
                if wasZero {
                    // #324: append the epoch SPAN of the dropped block + how far off it sits, so the strap log
                    // shows WHETHER the whole banked range is future-dated (safe to fast-forward-discard) or
                    // just a slice. `droppedImplausibleOldestTs/NewestTs` are the records' OWN dated values
                    // (the strap's wrong clock), captured by the #547 gate as it dropped them.
                    let span = BadClockDiagnostics.droppedSpanClause(
                        oldest: decoded.droppedImplausibleOldestTs,
                        newest: decoded.droppedImplausibleNewestTs,
                        now: blockNow)
                    log?("Backfill: dropped record(s) with an implausible timestamp (trim=\(trim))\(span) — the strap's clock is wrong (records dated far in the past or future), so those samples were kept apart rather than misfiled onto the wrong day. Fully charge and reconnect the strap so its clock re-syncs.")
                }
            }
            if decoded.heartRatesWithoutSkin > 0, !loggedHeartWithoutSkin {
                loggedHeartWithoutSkin = true
                log?("Skin: \(decoded.heartRatesWithoutSkin) record(s) of a block name a heart rate although the strap "
                    + "felt none (trim=\(trim)). They are stored without it.")
            }
            // #324: the strap RTC-state events (RTC_LOST / BOOT / SET_RTC) the #547 gate dropped for a bad
            // own-timestamp — the GROUND TRUTH that the clock reset. Sparse (not per-record), so log each as
            // it appears; the bad `rawTs` is the future/past base the RTC jumped to.
            let nowForRtc = blockNow
            for ev in decoded.droppedRtcEvents {
                log?("Backfill: strap reported \(ev.kind) with an implausible own-timestamp \(BadClockDiagnostics.isoDay(ev.rawTs)) (\(BadClockDiagnostics.hoursOffset(ev.rawTs, now: nowForRtc)) vs now) — the strap's RTC reset to a wrong base (#324/#928); this is the ground-truth cause of the future-dated banking, not a NOOP decode bug.")
            }
            // #891: packet types this chunk carried that the decoder has no case for. Logged the first
            // time each type appears so a long offload stays readable. This is the only place such a
            // record becomes visible: `default:` makes no row of it, so without this line an offload full
            // of an unmapped type reports a clean sync.
            for (typeName, n) in decoded.unhandledPacketTypes.sorted(by: { $0.key < $1.key }) {
                let firstSighting = sessionUnhandledPacketTypes[typeName] == nil
                sessionUnhandledPacketTypes[typeName, default: 0] += n
                if firstSighting {
                    log?("Backfill: the strap sent \(n) record(s) of packet type \(typeName), which this " +
                         "decoder has no rows for — they are kept as they came. If \(typeName) is not a name " +
                         "you recognise, this is a firmware record type NOOP has never mapped: please " +
                         "report it on #891 with the strap model and firmware build.")
                    // #891: and the bytes, so the report is actionable without the archive. First sighting only,
                    // so a long offload of one unmapped type still costs exactly one dump.
                    //
                    // Taken HERE rather than in the extractor, which is where the Android twin collects it:
                    // `extractHistoricalStreams` receives already-parsed frames, and `ParsedFrame.rawHex` is
                    // deliberately empty on the ingest fast path (`collectFields: false`, D#969), so reading
                    // it there would emit an empty dump on every real offload while passing any test that
                    // builds its own ParsedFrame. The raw bytes only exist at this level. Same log line on
                    // both platforms; no prefix cap, for the reason the reject dump has none.
                    if let line = Backfiller.unmappedTypeDumpLine(typeName: typeName, frames: d.frames,
                                                                  typeNames: parsed.map(\.typeName)) {
                        log?(line)
                    }
                }
            }
            // Diagnostic (#77): the AGGREGATE case — frames arrived but produced no rows at all (CRC fail /
            // unmapped layout / out-of-range timestamp). The per-version log above only catches unmapped
            // layouts; this catches CRC drops too. Surfaces in the user's strap log.
            // Classify FIRST: separate genuinely-undecodable SENSOR records from the strap's own
            // type-50 console/diagnostic frames, which decode to 0 rows by design and are NOT a loss
            // (the "rejected frames" red herring users kept reporting — #77/#120). Drives both the
            // log wording below and the archive guard further down.
            let rejected = d.rejected, setAside = d.setAside
            // Tally this chunk's outcome so a completed-but-empty session is distinguishable from a
            // caught-up one (#77 family): did it decode sensor rows, and was it console-only? The strap's debug
            // text behind the last END is no chunk of its own.
            let isConsoleOnly = decoded.isEmpty && setAside.isEmpty && d.highRate == 0
            if end != nil || !isConsoleOnly { onChunk?(!decoded.isEmpty, isConsoleOnly) }
            // A chunk that produced no rows AND held nothing to set aside was pure console output — say
            // so calmly so it doesn't read as data loss (the "rejected frames" red herring, #77/#120).
            if end != nil, isConsoleOnly {
                log?("Backfill: \(frames.count) frame(s) this chunk carried no sensor records (strap console/diagnostic output) — normal, nothing to persist (trim=\(trim)).")
            }
            // Log + hex-sample the GENUINE rejects whenever there are any — INCLUDING a partially-decoded
            // chunk (some good rows alongside CRC-failed / unmapped records), which used to archive those
            // raw bytes with no log line at all (only the all-empty case was observable). (ryanbr, PR #123)
            if !rejected.isEmpty {
                log?("Backfill: \(rejected.count) undecodable sensor record(s) of \(frames.count) frame(s) (trim=\(trim)) — archiving raw bytes before ack (CRC/unmapped layout).")
                // #91 / #30: dump a hex sample of the genuine rejects so an unmapped firmware's record
                // layout can be mapped from a user's strap log. Dump the FULL frame (not a 64-byte
                // prefix — v25/v26 records run ~84 B and the truncated tail is exactly where the
                // unmapped motion/HR fields sit), and sample a few more so one log carries enough
                // records to triangulate offsets. These only ever fire for unmapped firmware.
                rejectFramesSeen += rejected.count
                // #1992: spend from a SESSION budget, not a fresh 8 per chunk. See `hexDumpAllowance`.
                let sample = Array(rejected.prefix(Backfiller.hexDumpAllowance(rejected.count, rejectHexBudget)))
                var emptySkipped = 0
                for (i, f) in sample.enumerated() {
                    // #1007: an all-zero frame has no record layout to map, so its hex dump is pure log
                    // bloat (a strap emitting these produced ~4 MB of all-00). Keep the WARNING count above.
                    if isEmptyRecordFrame(f) { emptySkipped += 1; continue }
                    let hex = f.map { String(format: "%02x", $0) }.joined()
                    log?("Backfill: rejected frame[\(i)] \(f.count)B: \(hex)")
                    rejectHexBudget -= 1
                }
                if emptySkipped > 0 {
                    log?("Backfill: #1007 \(emptySkipped)/\(sample.count) sampled frame(s) all-zero (empty payload) - hex dump skipped")
                }
                // Say ONCE that the sample is capped, so a reader knows the dump is a sample rather than
                // everything the strap sent, and where the rest lives.
                if rejectHexBudget <= 0, !rejectHexSuppressedNoted {
                    rejectHexSuppressedNoted = true
                    log?("Backfill: hex dumps capped at \(Backfiller.rejectHexDumpBudget) frame(s) while this connection lasts "
                         + "(\(rejectFramesSeen) reject frame(s) seen so far); the complete records are in the "
                         + "reject archive. Sample is enough to map a layout (#1992)")
                }
            }
            // Commit the decoded rows FIRST (durable). Doing this before the reject archive means a
            // rare insert failure — which returns and re-sends the whole chunk next session — can't
            // leave duplicate lines in the append-only reject archive.
            let counts: (hr: Int, rr: Int, events: Int, battery: Int, spo2: Int, skinTemp: Int, resp: Int, gravity: Int)
            // #1008/#1118: census the batch BEFORE it is stored — the only place the decoder's own
            // emission can be measured, since every existing R-R number is taken after the ON CONFLICT key
            // has already absorbed part of it.
            let rrCensus = RrEmissionStats.compute(decoded.rr.map { (ts: $0.ts, rrMs: $0.rrMs) })
            do {
                counts = try await store.insert(decoded, deviceId: deviceId, clock: .strapClockRaw)
            } catch {
                if outlived(token, trim: trim, stored: false) { return held(.syncOver) }   // not this session's stall
                // Diag (#601): the decoded rows couldn't be written — this is the "history stalls but live HR
                // works" class. We return WITHOUT acking so the strap keeps this chunk and re-sends it next
                // session (no data loss), but a silent return left a strap log with no trace of the stall.
                log?("Backfill: failed to persist decoded rows (trim=\(trim)): \(error) — holding ack so the strap re-sends this chunk; history won't advance until the write succeeds.")
                persistStalled = true   // #57: stall ALL further acks so an empty END can't advance past this
                return held(.rowsNotStored)
            }
            found.newRows = HistoryBlock.rowCounts(counts)
            // Past this point everything belongs to the session: its tallies, the archive (a re-sent chunk would
            // archive its rejects again), the cursor and the ack.
            if outlived(token, trim: trim, stored: true) { return held(.syncOver) }
            onBankedOffload(counts)
            // Success-side observability (#150): tally what actually persisted so the session can emit
            // "persisted N rows (M with motion) across K day(s)" — the win-rate signal a log never had.
            let tally = Backfiller.chunkTally(counts: counts, timestamps: decoded.gravity.map(\.ts) + decoded.hr.map(\.ts))
            sessionRowsPersisted += tally.rows
            // #1008/#1118 census accumulation (pre-storage `offered` vs post-key `inserted`).
            sessionRrOffered += rrCensus.intervals
            sessionRrInserted += counts.rr
            sessionRrSumMs += rrCensus.sumRrMs
            if rrCensus.intervals > 0 {
                let lo = decoded.rr.map(\.ts).min() ?? 0
                let hi = decoded.rr.map(\.ts).max() ?? 0
                sessionRrMinTs = min(sessionRrMinTs ?? lo, lo)
                sessionRrMaxTs = max(sessionRrMaxTs ?? hi, hi)
                for i in 0..<4 { sessionRrHist[i] += rrCensus.perSecond[i] }
                for i in 0..<8 { sessionRrGapHist[i] += rrCensus.gapHist[i] }
                for i in 0..<4 { sessionRrFill[i] += rrCensus.fill[i] }
            }
            for window in decoded.ppgWaveform {
                lightWindows.all += 1
                if let base = window.baseCode {
                    lightWindows.withBase += 1
                    lightWindows.lowest = min(lightWindows.lowest ?? base, base)
                    lightWindows.highest = max(lightWindows.highest ?? base, base)
                }
                if window.samples.contains(where: isSaturatedPpgDelta) { lightWindows.saturated += 1 }
            }
            sessionMotionRows += tally.motion
            sessionSkinTempRows += counts.skinTemp
            sessionNightKeys.formUnion(tally.nights)

            // Connection test mode: per-chunk offload PROGRESS (running session totals), so a report shows
            // the offload advancing rather than only its final outcome. Gated zero-cost.
            emitConnection("offload progress trim=\(trim) chunkRows=\(tally.rows) "
                + "sessionRows=\(sessionRowsPersisted) sessionMotion=\(sessionMotionRows) nights=\(sessionNights)")

            // #77 / #91 / STRAP-054: any frame of this chunk that became no row must be ARCHIVED before we
            // ack — the ack frees the strap's copy, so the archive is the only one left. An archive write
            // FAILURE aborts the chunk (no setCursor, no ack) so the strap re-sends it next session.
            if !setAside.isEmpty {
                if let cursor, endData != nil {
                    let refusal = await keepAside(setAside, trim: cursor, clock: ref)
                    if outlived(token, trim: trim, stored: true) { return held(.syncOver) }
                    if let refusal {
                        log?(refusal == .archiveFull
                             ? "Backfill: no room on the phone for \(setAside.count) record(s) that became no row (trim=\(trim)) — NOT acking, so the strap keeps them. Free some space on the phone and sync again."
                             : "Backfill: rejected-frame archive failed (trim=\(trim)) — holding ack so the strap re-sends.")
                        persistStalled = true   // #57
                        return held(refusal)
                    }
                } else {
                    log?("Backfill: short HISTORY_END has no complete token for rejected records — the strap keeps them for replay.")
                }
            }

            // Counted here and not at the read: a chunk whose write failed comes again, and would count twice.
            sessionLeftOut.merge(d.leftOut)
            found.leftOut = d.leftOut
            found.records = d.records
            broken = Set(d.decoded.leftOutFrames.filter { $0.reason == .failedCheck }.map { d.frames[$0.index] })
            if !isClockRead, !isConsoleOnly { syncTotals.blocksWithoutClock += 1 }

            // A short END frees nothing, so the strap keeps those records for replay.
            if d.highRate > 0, let cursor, endData != nil {
                let kept = await keepHighRate(frames.filter {
                    isHighRateHistoryFrame($0, family: fam,
                                           allowUnfamiliarHistoryWrapperRouting: piece.frameOrigins[$0] == .dataChannel)
                }, trim: cursor, clock: ref)
                if outlived(token, trim: trim, stored: true) { return held(.syncOver) }
                guard kept.refusal == nil else {
                    log?("Backfill: \(d.highRate) high-rate record(s) of this block could not be written (trim=\(trim)) — NOT acking, so the strap keeps them. They come only after raw data was switched on.")
                    persistStalled = true   // #57
                    return held(kept.refusal ?? .notArchived)
                }
                found.highRate = d.highRate
                found.highRateGone = kept.gone
            }

            // The research outbox is independent of the mandatory archive above.
            #if canImport(Compression)
            if enableRawCapture {
                let meta = RawBatchMeta(
                    // A block that comes again can hold more than the first time, and a batch is never written over.
                    batchId: "hist-\(deviceId)-\(cursor.map(String.init) ?? UUID().uuidString)-"
                        + ChargeModelHash.sha256Hex(frames.map { Data($0).base64EncodedString() }.joined(separator: ",")),
                    deviceId: deviceId,
                    clockRef: ref,
                    capturedAt: Int(sessionClock.commitInstant().timeIntervalSince1970),
                    startTs: ref.wall,
                    endTs: ref.wall,
                    frameCount: frames.count,
                    byteSize: frames.reduce(0) { $0 + $1.count })
                do { try await store.enqueueRawBatch(meta, frames: frames) } catch {
                    if outlived(token, trim: trim, stored: true) { return held(.syncOver) }
                    // Diag (#601): raw-capture is ON and the raw batch couldn't be enqueued. Hold the ack
                    // (return) so the strap re-sends — the research toggle's contract is that raw is durable
                    // before the trim advances. Surface it so a stalled offload with raw-capture on is visible.
                    log?("Backfill: failed to enqueue raw batch (trim=\(trim)): \(error) — holding ack so the strap re-sends this chunk; raw capture must be durable before the trim advances.")
                    persistStalled = true   // #57
                    return held(.rawNotStored)
                }
                if outlived(token, trim: trim, stored: true) { return held(.syncOver) }
                rawBatchConfirmed = true
            }
            #endif
        }

        // #150 / #783 / #1: trim=0xFFFFFFFF is the strap's "no valid flash cursor" sentinel. Its MEANING
        // depends on whether this run already banked anything. On the FIRST end of a fresh offload it means
        // "no banked history" (a clock/charge state). But the auto-continuation (#364) re-kicks
        // SEND_HISTORICAL after a run that DID persist rows, and the very next end then carries 0xFFFFFFFF
        // to mean "you are caught up, nothing left past the last trim", NOT "no history". Emitting the scary
        // "fully charge it" line there was wrong and alarmed users whose strap had just synced fine (#783).
        // We gate this AFTER the persist block (#1): a bad-clock/flash strap can emit records on the SAME
        // 0xFFFFFFFF END, so `sessionRowsPersisted` must already include THIS end's own rows before the
        // pick, otherwise a records-bearing no-cursor END false-alarms "no banked history". So gate on
        // `sessionRowsPersisted == 0` HERE: if rows landed (this run or this END), log the neutral caught-up
        // line; a genuinely empty session (0 rows) still gets the real no-history guidance. Logs once per
        // session (loggedNoCursor) and the ack still proceeds below.
        if cursor == 0xFFFFFFFF, !loggedNoCursor {
            loggedNoCursor = true
            log?(Backfiller.noCursorLine(rowsPersisted: sessionRowsPersisted, continuedAfterRows: continuedAfterRows,
                                         strapOffWrist: strapOffWrist))
            // Connection test mode: the no-cursor sentinel as a compact tagged line (gated zero-cost).
            emitConnection(ConnectionTrace.noCursorLine())
        }

        // A short END still closes and banks the chunk, but it cannot advance flash trim.
        guard !sawShortEnd, let cursor, let endData else { return held(.shortEnd) }

        // #57: if an EARLIER chunk this session failed to persist, do NOT advance the cursor or ack — not
        // even for this (possibly empty/metadata) END. An empty END skips the insert and never throws;
        // acking it would trim the strap PAST the held records-carrying chunks, freeing history we never
        // stored. Stall the whole offload until a fresh session with a working store re-offers everything
        // past the last GOOD ack. Twin of the Android guard.
        if persistStalled {
            log?("Backfill: persist stalled earlier this session — NOT acking trim=\(trim) so the strap can't trim past un-stored history. Reconnect once the store is healthy (#57).")
            return held(.earlierBlockHeld)
        }
        if hasHeld {
            log?("Backfill: an earlier END of this sync was held — NOT acking trim=\(trim), so the strap sends it again.")
            return held(.earlierBlockHeld)
        }
        // Everything that came is stored, and the END stands for more than that. Taken before the wait: what is missed during
        // it belongs to a later block.
        let hadLossSinceAccepted = missed || piece.hasLost || piece.hasMoreBefore
        let lost: StrapFrameCount.Lost = missed || (piece.hasLost && piece.hasMoreBefore) ? .somewhere
            : piece.hasLost ? .inTheBlock : .nothing
        missed = false

        let wallNowForCheck = Int(sessionClock.commitInstant().timeIntervalSince1970)
        let priorCovered = lastCoveredReceipt
        lastCoveredReceipt = nil
        var coveredProposal: StrapFrameCount.CoveredHoldCandidate? = nil
        if !isRepeated,
           family == .whoop5,
           frames.isEmpty,
           came.isEmpty,
           broken.isEmpty,
           lost == .nothing,
           !hadLossSinceAccepted,
           keptElsewhere == 0,
           let end,
           let covered = priorCovered,
           covered.hostSubmitted,
           covered.family == .whoop5,
           covered.receipt.source == source,
           covered.receipt.attempt == owner,
           covered.receipt.generation == linkGeneration,
           covered.receipt.sequence == contiguous,
           end.isClockOnlyChange(from: covered.end),
           let trimPage = StrapFrameCount.trimCursor(in: endData),
           let declaredCount = end.frames, declaredCount > 0,
           let heldUnix = end.unix,
           let heldSubsec = end.subsec,
           let priorUnix = covered.end.unix,
           let priorSubsec = covered.end.subsec,
           wallNowForCheck > 0 {
            coveredProposal = StrapFrameCount.CoveredHoldCandidate(
                version: StrapFrameCount.CoveredHoldCandidate.currentVersion,
                source: source,
                family: family.rawValue,
                attemptId: owner.uuidString,
                receiptRevision: covered.receipt.revision,
                receiptSequence: covered.receipt.sequence,
                receiptDigest: covered.receipt.digest,
                endHex: endData.hexLower,
                trimPage: trimPage,
                declaredCount: declaredCount,
                heldEndHash: crc32(endData),
                heldEndUnix: heldUnix,
                heldEndSubsec: heldSubsec,
                priorEndUnix: priorUnix,
                priorEndSubsec: priorSubsec,
                hostSubmitted: true,
                priorRangeRead: covered.priorRange.readPointer,
                priorRangeWrite: covered.priorRange.writePointer,
                priorRangeCapacity: covered.priorRange.capacity,
                createdAtUnix: wallNowForCheck,
                successorObligation: nil
            )
        }

        let frameCount = StrapFrameCount(store: store, deviceId: deviceId)
        let checked: StrapFrameCount.Verdict
        do {
            checked = try await frameCount.check(.init(
                frames: came, elsewhere: keptElsewhere, said: isRepeated ? nil : end?.frames, lost: lost,
                broken: broken, end: endData, endUnix: unix, endSubsec: end?.subsec, family: family,
                frameOrigins: piece.frameOrigins, liveChannelEventKeys: piece.liveChannelEventKeys,
                externalRange: externalRange,
                freshExternalRange: freshExternalRangeForAttempt,
                attemptId: owner,
                isFirstBlockOfSync: sequence == 1 && contiguous == 0,
                nowUnix: wallNowForCheck,
                coveredProposal: coveredProposal))
        } catch {
            if outlived(token, trim: trim, stored: !frames.isEmpty) { return held(.syncOver) }
            // Without the notes nobody can say whether the block is whole.
            log?("Backfill: what was noted of this strap's blocks could not be read or written (trim=\(trim)): \(error) — NOT acking, so the strap sends the block again.")
            persistStalled = true
            return held(.cursorNotStored)
        }
        checked.lines.forEach { log?($0) }
        if outlived(token, trim: trim, stored: !frames.isEmpty) { return held(.syncOver) }

        let adjacentDiag: AdjacentEndDiagnostics?
        if let end, let prev = previousAcceptedEndForDiag, (frames.isEmpty || prev.data == end.data) {
            let fullTokenEq = end.data != nil && end.data == prev.data
            let secEq = end.unix != nil && end.unix == prev.unix
            let subsecEq = end.subsec != nil && end.subsec == prev.subsec
            let declEq = (end.frames ?? 0) > 0 && end.frames == prev.frames
            let diag = AdjacentEndDiagnostics(
                fullTokenEqual: fullTokenEq,
                secondsEqual: secEq,
                subsecondEqual: subsecEq,
                declarationEqual: declEq,
                startSinceAccepted: sawStartSinceLastAcceptedEnd,
                bodySinceAccepted: !frames.isEmpty,
                lossSinceAccepted: hadLossSinceAccepted || !broken.isEmpty,
                receiptMatched: checked.candidateReceiptMatched,
                hostSubmitted: checked.candidateHostSubmitted || (priorCovered?.hostSubmitted == true && fullTokenEq),
                rangeEligible: checked.candidateRangeEligible
            )
            adjacentDiag = diag
            if checked.held != nil {
                log?(diag.redactedLogLine)
            }
        } else if checked.evaluatedCandidateHold {
            let diag = AdjacentEndDiagnostics(
                fullTokenEqual: false,
                secondsEqual: false,
                subsecondEqual: false,
                declarationEqual: false,
                startSinceAccepted: sawStartSinceLastAcceptedEnd,
                bodySinceAccepted: !frames.isEmpty,
                lossSinceAccepted: hadLossSinceAccepted || !broken.isEmpty,
                receiptMatched: checked.candidateReceiptMatched,
                hostSubmitted: checked.candidateHostSubmitted,
                rangeEligible: checked.candidateRangeEligible
            )
            adjacentDiag = diag
            log?(diag.redactedLogLine)
        } else {
            adjacentDiag = nil
        }

        // Unresolved loss, damage, or count discrepancy ALWAYS holds the block and latches holdback
        // for all later blocks in the sync. Repeated loss stops the sync cleanly until a verified complete replay.
        if let why = checked.held {
            hasHeld = true
            if checked.stopSync {
                isBackfilling = false
            }
            log?("Backfill: NOT acking trim=\(trim) (\(why.rawValue)), so the strap sends it again.")
            var answer = held(why)
            answer.stopSync = checked.stopSync
            answer.adjacentEndDiag = adjacentDiag
            return answer
        }
        guard checked.neverCame == 0 else {
            hasHeld = true
            isBackfilling = false
            log?("Backfill: NOT acking trim=\(trim) (\(checked.neverCame) frame(s) missing), so the strap sends it again.")
            var answer = held(.frameMissed)
            answer.stopSync = true
            answer.adjacentEndDiag = adjacentDiag
            return answer
        }
        found.neverCame = 0

        // Blocker 6 (iOS / direct host gate): NEVER clear ANY persisted hold or advance `strap_trim` when
        // host ACK permission is false (e.g., peek mode with raw capture off) or when raw capture is required
        // and not durable. Decoded rows were already persisted above; withhold receipt/cursor/hold-clearance.
        if !mayClearHoldAndAdvanceTrim() {
            if checked.clearHold {
                hasHeld = true
            }
            var withheld = held(.rawNotStored)
            withheld.adjacentEndDiag = adjacentDiag
            return withheld
        }

        // Blocker 6 (Android two-phase generalization): when `deferCandidateClearanceUntilHostRawConfirmed`
        // is enabled, NEVER clear ANY persisted hold (covered-candidate OR ordinary exact-replay / superset /
        // external-trim) or emit `.tell` before Android confirms host ACK permission (`mayTell`) AND verified
        // provisional raw-archive durability for this block!
        if checked.clearHold && deferCandidateClearanceUntilHostRawConfirmed {
            guard source == deviceId, !storeReplaced(), sequence == contiguous + 1,
                  let end else {
                hasHeld = true
                var answer = held(.earlierBlockHeld)
                answer.adjacentEndDiag = adjacentDiag
                return answer
            }
            if checked.clearHoldViaCandidate && freshExternalRangeForAttempt == nil {
                hasHeld = true
                var answer = held(.earlierBlockHeld)
                answer.adjacentEndDiag = adjacentDiag
                return answer
            }
            let blockDigest = HistoryBlockReceipt.blockDigest(frames: frames, end: endData)
            let hostRawFrames = frames.filter {
                !isHighRateHistoryFrame($0, family: family,
                                        allowUnfamiliarHistoryWrapperRouting: piece.frameOrigins[$0] == .dataChannel)
            }
            let expectedHostRawCount = hostRawFrames.count
            let expectedHostRawBytes = hostRawFrames.reduce(Int64(0)) { $0 + Int64($1.count) }
            pendingCandidateClearance = PendingCandidateClearance(
                token: token,
                source: source,
                linkGeneration: linkGeneration,
                owner: owner,
                sequence: sequence,
                frames: frames,
                expectedHostRawFrameCount: expectedHostRawCount,
                expectedHostRawByteSize: expectedHostRawBytes,
                found: found,
                cursor: cursor,
                endData: endData,
                end: end,
                digest: blockDigest,
                clearHoldViaCandidate: checked.clearHoldViaCandidate,
                freshRange: freshExternalRangeForAttempt,
                verifiedRecordMarks: checked.verifiedRecordMarks,
                verifiedActualCount: checked.verifiedActualCount,
                nowUnix: wallNowForCheck,
                adjacentEndDiag: adjacentDiag
            )
            var provisional = held(.rawNotStored)
            provisional.pendingHostRawConfirm = true
            provisional.pendingEndData = endData.hexLower
            provisional.pendingReceiptDigest = blockDigest
            provisional.adjacentEndDiag = adjacentDiag
            return provisional
        }

        let receipt: HistoryBlockReceipt
        do {
            guard source == deviceId, !storeReplaced(), sequence == contiguous + 1 else {
                hasHeld = true
                return held(.earlierBlockHeld)
            }
            if checked.clearHold {
                // Blocker 8 Transaction 2: commit receipt + `strap_trim` + hold/candidate deletion
                // in ONE atomic SQLite `durableWrite` transaction.
                receipt = try await HistoryBlockReceipt.persistClearingHold(
                    store: store,
                    source: source,
                    frames: frames,
                    rows: found.newRows,
                    generation: linkGeneration,
                    attempt: owner,
                    sequence: sequence,
                    end: endData,
                    trimCursor: Int(cursor),
                    clearHoldCursors: frameCount.clearHoldCursorNames,
                    clearStateKey: frameCount.coveredCandidateName,
                    expectedPriorReceipt: checked.expectedPriorReceiptForCommit,
                    permit: nil
                )
            } else {
                receipt = try await HistoryBlockReceipt.persist(store: store, source: source, frames: frames,
                    rows: found.newRows, generation: linkGeneration, attempt: owner, sequence: sequence, end: endData)
                guard token == session, source == deviceId, !storeReplaced(), !Task.isCancelled else { return held(.syncOver) }
                try await store.setCursor(WhoopStore.strapTrimCursor, Int(cursor))
            }
        } catch {
            if outlived(token, trim: trim, stored: !frames.isEmpty) { return held(.syncOver) }
            // Diag (#601): decoded (and raw, if on) are durable but the strap_trim cursor write failed. We
            // return WITHOUT acking — acking now would let the strap trim past records the cursor hasn't
            // recorded, so on reconnect the offload could replay or skip. Holding the ack keeps it safe; the
            // strap re-offers this chunk next session. A silent return here was a prime "history won't advance"
            // suspect with nothing in the log to confirm it.
            log?("Backfill: failed to write strap_trim cursor (trim=\(trim)): \(error) — holding ack so the strap re-sends this chunk; history won't advance until the cursor write succeeds.")
            persistStalled = true   // #57
            return held(.cursorNotStored)
        }

        // The cursor write is the last await. It is also what puts this block's rows on the disk for good
        // (`WhoopStore.setCursor`), so nothing may be stored for the block after it. `strap_trim` is written and
        // never read back, so a stale one is harmless, but the ack and `lastAckedTrim` must not follow it.
        if outlived(token, trim: trim, stored: !frames.isEmpty) { return held(.syncOver) }
        if sawShortEnd { return held(.shortEnd) }
        guard !Task.isCancelled, !storeReplaced(), !hasHeld, !persistStalled,
              let grant = AckAuthority(receipt, end: endData, source: deviceId,
                                       generation: linkGeneration, attempt: attempt, after: contiguous) else {
            hasHeld = true
            return held(.earlierBlockHeld)
        }
        contiguous = grant.receipt.sequence
        lastAckChunkRawDurable = rawBatchConfirmed
        lastAcceptedEnd = end
        previousAcceptedEndForDiag = end
        sawStartSinceLastAcceptedEnd = false
        if !isRepeated && !frames.isEmpty {
            lastCoveredReceipt = makeCoveredReceiptState(receipt: receipt, end: end, frames: frames)
        }
        ackTrim(cursor, grant.end)
        lastAckedTrim = cursor   // #364: record the advanced cursor for the auto-continue spin-detector
        var finalAnswer = HistoryBlockAnswer(.tell(endData: endData.hexLower), found)
        finalAnswer.adjacentEndDiag = adjacentDiag
        return finalAnswer
    }

    /// nil once `frames` are on the disk, otherwise why their block has to be held.
    private func keepAside(_ frames: [[UInt8]], trim: UInt32, clock: ClockRef) async -> HistoryHeldReason? {
        guard let archives else {
            guard let rejectedSink else { return .noArchive }
            return await rejectedSink(frames, trim, family) ? nil : .notArchived
        }
        // Off the main actor: this waits for the disk, and the live frames wait for the main actor.
        let owner = deviceId, sentBy = family
        return await Task.detached { () -> HistoryHeldReason? in
            do {
                try archives.archive(for: owner).keep(frames, trim: trim, family: sentBy, clock: clock)
                return nil
            } catch {
                return error is RawHistoryArchive.Full ? .archiveFull : .notArchived
            }
        }.value
    }

    /// The same for the high-rate records of a block. `gone` is how many older ones gave way.
    private func keepHighRate(_ frames: [[UInt8]], trim: UInt32, clock: ClockRef) async -> (refusal: HistoryHeldReason?, gone: Int) {
        guard let archives else { return (.noArchive, 0) }
        let owner = deviceId
        return await Task.detached { () -> (refusal: HistoryHeldReason?, gone: Int) in
            do { return (nil, try archives.archive(for: owner).keepHighRate(frames, trim: trim, clock: clock)) } catch { return (.notArchived, 0) }
        }.value
    }

    /// True when the session `token` was read in has ended, with the one line that says so (always-on: rare, and
    /// the only trace). `stored` says whether the chunk's rows were written before it was noticed.
    private func outlived(_ token: Int, trim: String, stored: Bool) -> Bool {
        guard token != session else { return false }
        log?("Backfill: the offload session ended while chunk trim=\(trim) was in progress; "
             + (stored ? "its rows are stored, " : "")
             + "nothing more of it is written and it is not acked, so the strap keeps it to re-send")
        return true
    }

    /// The link ended. An END still in its writes stops at its next resume; the chunk being assembled belongs
    /// to the link and is left for `begin()` to clear, as before.
    public func linkEnded() {
        logLeftOut()
        session &+= 1
        lastCoveredReceipt = nil
        pendingCandidateClearance = nil
        freshExternalRangeForAttempt = nil
    }

    /// Called when a backfill watchdog timer fires (strap went silent mid-offload).
    /// Clears state without acking — the chunk was never durably committed.
    public func timeoutFired() {
        logLeftOut()
        isBackfilling = false
        if chunk.contains(where: isOnlyInHistory) || piece.hasLost { missed = true }
        chunk.removeAll(keepingCapacity: true)
        piece = Piece()
        chunkOpen = false
        lastCoveredReceipt = nil
        pendingCandidateClearance = nil
        freshExternalRangeForAttempt = nil
    }
}
