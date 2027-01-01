import Foundation
import StrandCore

/// All access is serialized by ShadowSession's admission lock. Each waiting thread retains its
/// own reference to a single result, even after retirement removes that result from the index.
final class OffloadResult: @unchecked Sendable {
    let ready = DispatchGroup()
    private(set) var result: Bool?
    /// What became of the block, for a caller that asked for more than yes or no.
    private(set) var answer: HistoryBlockAnswer?
    var deadline: DispatchTime?

    init() { ready.enter() }

    func finish(_ success: Bool) {
        guard result == nil else { return }
        result = success && (deadline.map { DispatchTime.now() <= $0 } ?? true)
        ready.leave()
    }

    /// The first result stays. An answer that comes after the caller stopped waiting is not given out, so nobody can
    /// tell the strap by it any more.
    func finish(_ answer: HistoryBlockAnswer) {
        guard result == nil else { return }
        self.answer = answer
        finish(answer.endData != nil)
    }
}

final class OffloadReceipts {
    var attempt: Int64?
    private var receipts: [Int64: OffloadResult] = [:]
    private var order: [Int64] = []

    subscript(_ id: Int64) -> OffloadResult? { receipts[id] }

    func register(_ id: Int64) -> OffloadResult? {
        guard id > 0, receipts[id] == nil else { return nil }
        if order.count >= ShadowSession.bankedMemory {
            guard let i = order.firstIndex(where: { receipts[$0]?.result != nil }) else { return nil }
            receipts.removeValue(forKey: order.remove(at: i))
        }
        let result = OffloadResult()
        receipts[id] = result
        order.append(id)
        return result
    }

    func retire() {
        receipts.values.forEach { $0.finish(false) }
        receipts.removeAll()
        order.removeAll()
        attempt = nil
    }
}
