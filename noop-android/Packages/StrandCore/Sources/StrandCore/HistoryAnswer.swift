import Foundation
import WhoopProtocol

/// Why the strap may not be told that a block arrived. It then keeps the block and sends it again.
public enum HistoryHeldReason: String, Codable, Sendable, CaseIterable {
    /// The block was closed before, by the idle timeout or by HISTORY_COMPLETE, and what had come of it was let go.
    case blockClosed
    /// A restore replaced the database under this process.
    case storeReplaced
    /// The sync or the link ended while the block was being stored.
    case syncOver
    /// The rows, the frames without a row, the raw copy or the cursor could not be written.
    case rowsNotStored, notArchived, rawNotStored, cursorNotStored
    /// The phone has no room for the frames without a row (`RawHistoryArchive.Limits`). End the sync and say so: the
    /// strap keeps everything from this block on, and it is taken once there is room.
    case archiveFull
    /// There are frames without a row or high-rate records, and nobody gave an archive for them. Its other records are stored.
    case noArchive
    /// An END of this sync did not carry the eight bytes that tell the strap, or the strap ended the sync with a block
    /// open, which got no END at all.
    case shortEnd
    /// An earlier block of this sync was held. Telling the strap about this one would free that one as well.
    case earlierBlockHeld
    /// Something the strap sent in this sync is nowhere but on the strap: it was lost on the way, the END says more frames
    /// than came (`StrapFrameCount`), it came when no block was open, or it was let go when the strap fell silent. The next
    /// sync brings it again.
    case frameMissed
    /// A frame of the block came damaged. It is kept as it came, like everything else in the block, and the strap may have a
    /// better copy. So the block is asked for again, and not for ever (`StrapFrameCount`).
    case frameBroken
    /// The caller stopped waiting before the block was stored.
    case tooLate
    /// No END with this number came in this sync.
    case unknownBlock
}

/// What the caller does about the strap when a block has been worked through. There is no third case, and no block
/// that has both.
public enum HistoryVerdict: Codable, Sendable, Equatable {
    /// Every frame of the block, and of every block before it in this sync, is a row or is in the archive, and all of
    /// that is on the disk. `endData` holds the eight bytes of the END, in hex: sending them back tells the strap.
    case tell(endData: String)
    case held(because: HistoryHeldReason)
}

/// What a block held, as far as it was read.
public struct HistoryFindings: Codable, Sendable, Equatable {
    public internal(set) var frames = 0
    /// Records of the strap's history that were read (`HistoryBlock.records`), the intact ones by layout, and the first one's layout.
    public internal(set) var records = 0, layouts: [String: Int] = [:], firstLayout: Int?
    /// Rows by kind: what the block holds, and what of it was new in the store.
    public internal(set) var readRows: [String: Int] = [:], newRows: [String: Int] = [:]
    public internal(set) var leftOut = LeftOut()
    /// How many more frames the END of this block says than ever came whole. Above 0 only when the strap may be told all the same,
    /// because asking again brought nothing (`StrapFrameCount`). One that came damaged is in `leftOut` as well.
    public internal(set) var neverCame = 0
    /// High-rate records of the block, which are kept apart, and how many older ones gave way for them (`RawHistoryArchive.keepHighRate`).
    public internal(set) var highRate = 0, highRateGone = 0
    /// The first and the last second the block has a heart rate, a beat or a movement for.
    public internal(set) var oldestSec: Int?, newestSec: Int?

    /// Nothing in it but the strap's debug text and its bookkeeping.
    var isEmpty: Bool { readRows.isEmpty && leftOut.total == 0 && highRate == 0 }
}

/// What became of one block of history. Outside this package nobody can make one that says `tell`, so whoever has
/// the bytes may send them.
public struct HistoryBlockAnswer: Codable, Sendable, Equatable {
    public let verdict: HistoryVerdict
    public let found: HistoryFindings
    /// Something of this sync could not be written, this block or one before it. It is told nothing more until the next one.
    public internal(set) var stalled = false
    /// True when the core stopped retries for this held block (repeated damage/deficit or unresolved prior hold).
    /// Serialized explicitly so Android can take the quiet exit without scraping log substrings.
    public internal(set) var stopSync = false
    /// What the core wrote for the strap log since the answer before this one.
    public var log: [String] = []

    /// For a caller that has to answer about a block without `Backfiller`.
    public init(heldBecause reason: HistoryHeldReason) { self.init(.held(because: reason), HistoryFindings()) }

    init(_ verdict: HistoryVerdict, _ found: HistoryFindings) {
        self.verdict = verdict
        self.found = found
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        verdict = try c.decode(HistoryVerdict.self, forKey: .verdict)
        found = try c.decode(HistoryFindings.self, forKey: .found)
        stalled = try c.decodeIfPresent(Bool.self, forKey: .stalled) ?? false
        stopSync = try c.decodeIfPresent(Bool.self, forKey: .stopSync) ?? false
        log = try c.decodeIfPresent([String].self, forKey: .log) ?? []
    }

    public var endData: String? {
        if case .tell(let endData) = verdict { return endData }
        return nil
    }

    public var heldBecause: HistoryHeldReason? {
        if case .held(let reason) = verdict { return reason }
        return nil
    }
}

/// What became of a whole sync, up to the moment it is asked.
public struct HistorySyncAnswer: Codable, Sendable, Equatable {
    /// Blocks that were worked through, held ones among them, and their frames.
    public internal(set) var blocks = 0, frames = 0
    /// Records that were read (`HistoryBlock.records`), and the days that the new rows belong to.
    public internal(set) var records = 0, nights = 0
    /// What was new in the store, by kind. `gravity` is the movement that sleep is read from.
    public internal(set) var newRows: [String: Int] = [:]
    public internal(set) var leftOut = LeftOut()
    /// Frames that never came, of the blocks that went through without them (`HistoryFindings.neverCame`).
    public internal(set) var neverCame = 0
    /// High-rate records that were kept, and older ones that gave way for them.
    public internal(set) var highRate = 0, highRateGone = 0
    /// What the strap page says about this sync, and those it goes on from, beside the rest. Nil when there is nothing to say.
    public internal(set) var note: String?
    /// A block could not be written, so nothing after it was told either.
    public internal(set) var stalled = false
    /// Something of this sync is still to come from the strap (`Backfiller.holdsBack`), so it has not brought the whole history,
    /// also when the strap says that it has.
    public internal(set) var holdsBack = false
    /// The strap said that it has no place in its memory to go on from (cursor 0xFFFFFFFF).
    public internal(set) var noFlashCursor = false
    /// Blocks that were read before the strap had said what its clock reads. Their records keep the time they say, and
    /// that time is wrong when the clock is. A block of debug text alone is not counted. `ClockCorrelation.reading`
    /// tells whether an answer can still come.
    public internal(set) var blocksWithoutClock = 0
    /// What the core wrote for the strap log since the last answer.
    public var log: [String] = []

    public init() {}

    mutating func add(_ block: HistoryBlockAnswer) {
        guard block.heldBecause != .blockClosed else { return }
        blocks += 1
        frames += block.found.frames
        records += block.found.records
        neverCame += block.found.neverCame
        highRate += block.found.highRate
        highRateGone += block.found.highRateGone
        newRows.merge(block.found.newRows, uniquingKeysWith: +)
    }
}
