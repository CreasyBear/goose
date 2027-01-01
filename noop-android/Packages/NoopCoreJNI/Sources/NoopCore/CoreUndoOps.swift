import Foundation
import GooseAppState
import GooseBiohack
import GRDB
import StrandCore
import WhoopStore

/// The Undo of workouts, nights, naps, recordings, answers and own foods, for Android. It needs no dose journal, so it answers also while that
/// does not open. `biohack.undoList` and `biohack.undo` have the same beside the doses.
///
/// - `undo.list {zone}` gives `{operations: [{id, kind, name, counts, madeAtMs, endsAtMs, day?}]}`, the newest first.
/// - `undo.run {operationId, zone}` gives `{answer, kind?, name?, atMs?, day?}`: `done`, `tooLate`, `notFound` or `changedSince`.
///
/// Time and 15-minute expiry come strictly from `store.clockNowMs()`; client-supplied `nowEpochMs` is ignored so RPC payloads
/// can never forge or extend an Undo window.
///
/// Every delete answers with `undoId`, the id in this list.
enum CoreUndoOps {
    private struct Args: Decodable {
        let zone: GooseZoneRecord
        let nowEpochMs: Int64?
        let operationId: String?
    }

    private struct List: Encodable { let operations: [UndoableOperation] }

    private struct Undone: Encodable {
        let answer: String
        let kind, name: String?
        let atMs: Int64?
        let day: String?
    }

    static func run(_ op: String, json: String, store: WhoopStore) async -> String {
        guard !Task.isCancelled else { return #"{"error":"cancelled"}"# }
        guard let args = try? JSONDecoder().decode(Args.self, from: Data(json.utf8)) else { return #"{"error":"invalidArguments"}"# }
        let storeNowMs = store.clockNowMs()
        do {
            switch op {
            case "undo.list":
                return CoreRead.json(List(operations: try await CanBeUndone.list(strap: store, journal: nil, zone: args.zone.pkZone,
                                                                                 nowMs: storeNowMs)))
            case "undo.run":
                guard let id = args.operationId else { return #"{"error":"invalidArguments"}"# }
                let (answer, day) = try await CanBeUndone.undo(id, strap: store, zone: args.zone.pkZone, nowMs: storeNowMs)
                let words = CoreBiohack.words(answer)
                return CoreRead.json(Undone(answer: words.answer, kind: words.kind, name: words.name, atMs: words.atMs, day: day))
            default: return #"{"error":"unknownOp"}"#
            }
        } catch { return failure(error) }
    }

    // This is the nonthrowing JNI boundary. Never include SQL, arguments, paths or user data.
    static func failure(_ error: any Error) -> String {
        if error is CancellationError || Task.isCancelled { return #"{"error":"cancelled"}"# }
        let reason = CoreStoreError.classify(error)
        let code = (error as? DatabaseError).map { String(describing: $0.extendedResultCode.rawValue) } ?? "none"
        NSLog("Record store failure %@ (SQLite %@)", reason.wireCode, code)
        return CoreRead.json(["error": reason.wireCode])
    }
}
